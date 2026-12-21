package com.u707t.panelfm.core.vfs.local

import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.partNameOf
import com.u707t.panelfm.core.vfs.Resumability
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.copyTreeNoFollow
import com.u707t.panelfm.core.vfs.deleteTolerant
import com.u707t.panelfm.core.vfs.deleteTreeNoFollow
import com.u707t.panelfm.core.vfs.isSymlinkNoFollow
import com.u707t.panelfm.core.vfs.VfsFileIdentityResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * 本地文件系统（含 /storage/emulated/0、外置卡、/ 与压缩包挂载点）。
 *
 * 关键点：
 *  - 写操作先落到同目录隐藏临时文件（`.name.panelfm.part`），commit 时原子改名，避免半成品可见；
 *  - 权限/属主通过 android.system.Os.stat 读取，chmod 通过 Os.chmod；
 *  - 支持按偏移读写（断点续传）。
 */
class LocalVfs(private val env: VfsEnv) : VirtualFileSystem, VfsFileIdentityResolver {

    override val id: String = "local"
    override val scheme: String = "local"
    override val label: String = "本地存储"

    override val capabilities = VfsCapabilities(
        rename = true,
        serverSideCopy = true,
        rangeRead = true,
        rangeWrite = true,
        resumable = Resumability.RANGE,
        permissions = true,
        space = true,
        symlinks = true,
        recursiveDelete = true,
        touch = true,
        setModified = true,
        streamingList = false,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    override suspend fun connect() {
        _state.value = VfsState.Ready
    }

    // ------------------------------------------------------------------ 路径映射

    fun toFile(uri: VfsUri): File = File(absolutePath(uri))

    fun absolutePath(uri: VfsUri): String = when (uri.authority) {
        LocalVolumes.AUTHORITY_EMULATED -> LocalVolumes.emulatedPath + uri.path.trimEnd('/')
        LocalVolumes.AUTHORITY_APP -> env.appDirs.filesDir + uri.path.trimEnd('/')
        // 「接收文件」卷：外部 App「用其他应用打开」的文件先落在 cache/incoming，
        // 预览 / 播放 / 编辑器都当普通本地文件处理；卷本身出现在主页本地列表与侧栏。
        LocalVolumes.AUTHORITY_INCOMING -> env.appDirs.incomingDir + uri.path.trimEnd('/')
        LocalVolumes.AUTHORITY_ROOT -> uri.path.trimEnd('/').ifEmpty { "/" }
        else -> {
            // vol:/storage/XXXX-XXXX 形式
            if (uri.authority.startsWith("vol:")) {
                "/" + uri.authority.removePrefix("vol:").replace('_', '/') + uri.path.trimEnd('/')
            } else {
                uri.path.trimEnd('/').ifEmpty { "/" }
            }
        }
    }

    /**
     * 把 `a/./b/../c` 折叠成 `a/c`（**纯字符串**，不碰磁盘、不解引用符号链接）。
     *
     * 为什么不用 `File.canonicalPath`：它会解析符号链接，把「链接指向哪」也当成落点，
     * 于是「用户主动建的软链」会被误判成接收目录；这里只需要挡 `..` 折返。
     * 越过根的 `..` 原样保留（交给系统拒绝），避免把路径「修」到别的目录上。
     */
    internal fun foldDotSegments(path: String): String {
        val absolute = path.startsWith("/")
        val segments = ArrayList<String>()
        path.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty() && segments.last() != "..") segments.removeAt(segments.size - 1)
                    else if (!absolute) segments.add("..")
                // 绝对路径上的 `..` 越过根：丢弃（等价于停在根）
                else -> segments.add(segment)
            }
        }
        val joined = segments.joinToString("/")
        return when {
            absolute -> "/$joined"
            else -> joined
        }
    }

    /**
     * Canonical path key for destructive-operation locks. `canonicalFile` resolves existing
     * symlinks and normalizes non-existent suffixes against the nearest existing ancestor.
     */
    override fun fileIdentityPath(uri: VfsUri): String? {
        if (uri.scheme != scheme) return null
        return runCatching { toFile(uri).canonicalPath.normalizeLocalIdentityPath() }.getOrNull()
    }

    /** Uses inode-aware identity when both entities exist, with canonical-path fallback for new targets. */
    override fun sameFileIdentity(left: VfsUri, right: VfsUri): Boolean? {
        if (left.scheme != scheme || right.scheme != scheme) return null
        return runCatching {
            val leftPath = toFile(left).canonicalFile.toPath()
            val rightPath = toFile(right).canonicalFile.toPath()
            if (Files.exists(leftPath) && Files.exists(rightPath)) {
                Files.isSameFile(leftPath, rightPath)
            } else {
                leftPath.toString().normalizeLocalIdentityPath() == rightPath.toString().normalizeLocalIdentityPath()
            }
        }.getOrNull()
    }

    private fun String.normalizeLocalIdentityPath(): String {
        val normalized = replace('\\', '/')
        return if (normalized == "/") normalized else normalized.trimEnd('/')
    }

    fun uriOf(authority: String, absolutePath: String): VfsUri {
        val path = when (authority) {
            LocalVolumes.AUTHORITY_EMULATED -> absolutePath.removePrefix(LocalVolumes.emulatedPath).ifEmpty { "/" }
            LocalVolumes.AUTHORITY_APP -> absolutePath.removePrefix(env.appDirs.filesDir).ifEmpty { "/" }
            LocalVolumes.AUTHORITY_INCOMING -> absolutePath.removePrefix(env.appDirs.incomingDir).ifEmpty { "/" }
            else -> absolutePath
        }
        return VfsUri.of("local", authority, path)
    }

    // ------------------------------------------------------------------ 列表 / 元数据

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> =
        withContext(env.dispatchers.io) {
            val dir = toFile(uri)
            if (!dir.exists()) throw VfsException.NotFound(uri)
            if (!dir.isDirectory) throw VfsException.ProtocolError("不是目录：${uri.path}")
            val children = dir.listFiles()
                ?: throw VfsException.Permission("无法读取目录：${uri.displayPath}（可能需要「所有文件访问」授权）")
            val filter = options.filter
            val items = children.asSequence()
                .filter { options.showHidden || !it.name.startsWith(".") }
                .filter { filter.isNullOrBlank() || it.name.contains(filter, ignoreCase = true) }
                .map { meta(uri, it) }
                .toList()
            sortFileItems(items, options.sort)
        }

    override suspend fun stat(uri: VfsUri): FileMetadata = withContext(env.dispatchers.io) {
        val f = toFile(uri)
        if (!f.exists() && !Files.isSymbolicLink(f.toPath())) throw VfsException.NotFound(uri)
        // 注意：这里 uri 已经是**文件自身**的 URI，不能再按「父目录 + 文件名」拼一次
        // （旧实现 meta() 内部统一 child(file.name)，导致 stat 得到 x.jpg/x.jpg → ENOTDIR）
        metaOf(uri, f)
    }

    /** 列表用：父目录 URI + 子项 File → 子项元数据 */
    private fun meta(parentUri: VfsUri, file: File): FileMetadata = metaOf(parentUri.child(file.name), file)

    /** 元数据（uri 必须是该文件/目录**自身**的 URI） */
    private fun metaOf(uri: VfsUri, file: File): FileMetadata {
        val attrs = runCatching { Os.stat(file.absolutePath) }.getOrNull()
        // lstat 才能识别符号链接（Os.stat 会跟随链接）
        val linkAttrs = runCatching { Os.lstat(file.absolutePath) }.getOrNull()
        val isDir = attrs?.let { OsConstants.S_ISDIR(it.st_mode) } ?: file.isDirectory
        val isLink = linkAttrs?.let { OsConstants.S_ISLNK(it.st_mode) }
            ?: runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        val ext = file.name.substringAfterLast('.', "").lowercase()
        return FileMetadata(
            uri = uri,
            name = file.name,
            isDirectory = isDir,
            isSymlink = isLink,
            size = if (isDir) -1L else runCatching { file.length() }.getOrDefault(-1L),
            lastModified = runCatching { file.lastModified() }.getOrDefault(-1L),
            mimeType = if (isDir) null else MimeTypes.of(ext),
            // 0xFFF：9 位权限 + setuid/setgid/sticky（属性面板显示 drwxrws---(2770) 需要特殊位）
            permissions = attrs?.let { it.st_mode and 0xFFF },
            owner = attrs?.let { it.st_uid.toString() },
            group = attrs?.let { it.st_gid.toString() },
            symlinkTarget = if (isLink) runCatching { Files.readSymbolicLink(file.toPath()).toString() }.getOrNull() else null,
        )
    }

    // ------------------------------------------------------------------ 写操作

    /**
     * 「接收文件」卷（`cache/incoming`）是**缓存**，不是存储：用户放进去的文件会被
     * [com.u707t.panelfm.core.vfs.local.LocalVolumes.INCOMING_WRITE_DENIED] 描述的三条清理路径
     * 无声删掉（`IncomingCache` 的 7 天 / 512 MB 规则、每次冷启动的清理、系统清缓存）。
     * 因此本地写入口一律显式拒绝，并提示「保存到内部存储」（2026-12-22 审计复核 🟡1）。
     *
     * 接收器自己写这一幕目录时**不走 VFS**（直接 `FileOutputStream` + `Files.move`），
     * 所以「用其他应用打开」的收文件链路不受影响；被挡住的只有用户在浏览页发起的写操作。
     * 只挡「往里写新内容」的入口：`delete` 仍然允许（删缓存是安全的），
     * `rename` 只挡**目标**在接收卷内（从接收卷移出去 = 用户主动保存到别处，必须放行）。
     *
     * 判据分两层（2026-12-22 复核）：
     *  1. 卷声明：`local://incoming/...` 直接拒；
     *  2. **落点**：`VfsUri` 不折叠 `..`，`local://app/../cache/incoming/x` 这种 authority 看着
     *     不是接收卷，[toFile] 拼出来的路径却是接收目录里的文件 —— 必须先把路径折叠再比一次，
     *     否则换个 URI 写法就绕过去了（写入仍然落进缓存目录）。
     */
    private fun denyIncomingWrite(uri: VfsUri) {
        if (uri.scheme != scheme) return
        if (uri.authority == LocalVolumes.AUTHORITY_INCOMING) {
            throw VfsException.Permission(LocalVolumes.INCOMING_WRITE_DENIED)
        }
        if (landsInIncoming(uri)) throw VfsException.Permission(LocalVolumes.INCOMING_WRITE_DENIED)
    }

    /** 折叠 `..` 之后，这个 URI 是否落在「接收文件」目录里（纯字符串判定，不碰磁盘）。 */
    private fun landsInIncoming(uri: VfsUri): Boolean {
        // 关键：先按 [absolutePath] 拼出**和 toFile 完全一样**的字符串，再整体折叠 ——
        // 先折叠 URI 路径会丢掉「从 filesDir 往上爬」的那几个 `..`，判据就白做了。
        val path = foldDotSegments(slash(absolutePath(uri)))
        val root = foldDotSegments(slash(File(env.appDirs.incomingDir).absolutePath)).trimEnd('/')
        fun inside(p: String) = p == root || p.startsWith("$root/")
        if (inside(path)) return true
        // Windows 上 `VfsUri.of` 会给盘符路径强加一个前导 `/`（`/C:/...`），
        // 而 `File.absolutePath` 是 `C:/...`：去掉前导斜杠再比一次（Android 上等价，不影响语义）。
        val trimmed = path.removePrefix("/")
        return trimmed != path && inside(trimmed)
    }

    private fun slash(p: String): String = p.replace('\\', '/')

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = withContext(env.dispatchers.io) {
        denyIncomingWrite(uri)
        val dir = toFile(uri)
        if (dir.exists()) return@withContext
        val ok = if (parents) dir.mkdirs() else dir.mkdir()
        if (!ok) throw VfsException.Io("创建目录失败：${uri.displayPath}")
    }

    override suspend fun touch(uri: VfsUri) = withContext(env.dispatchers.io) {
        denyIncomingWrite(uri)
        val f = toFile(uri)
        if (!f.createNewFile()) throw VfsException.Conflict(uri)
    }

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = withContext(env.dispatchers.io) {
        // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批（极速删除 20 个文件时
        // 第 3 个失败不该让后 17 个不处理，也不该让用户看不出删到哪）。
        deleteTolerant(uris, onProgress) { u ->
            val f = toFile(u)
            if (f.exists() || Files.isSymbolicLink(f.toPath())) {
                if (!deleteRecursively(f)) throw VfsException.Permission("删除失败：${u.displayPath}")
            }
        }
    }

    private fun deleteRecursively(f: File): Boolean {
        // 符号链接：只删链接本身，绝不递归进链接指向的目录
        // （旧实现用 File.isDirectory 会跟随链接，可能把链接目标里的文件删光——数据丢失）
        // 实现收敛到 core:vfs-api 的 deleteTreeNoFollow：回收站跨卷删除用的是同一份语义
        // （v2.7.6，审计 🔵2：以前 TrashService 用标准库 copyRecursively/deleteRecursively 会跟随链接）。
        return f.deleteTreeNoFollow()
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = withContext(env.dispatchers.io) {
        // 只挡目标：把收到的副本「移出」接收卷（rename 到内部存储）是用户主动保存，必须放行。
        denyIncomingWrite(to)
        val src = toFile(from)
        val dst = toFile(to)
        if (src.absolutePath == dst.absolutePath) return@withContext true
        if (dst.exists() || Files.isSymbolicLink(dst.toPath())) throw VfsException.Conflict(to)
        dst.parentFile?.mkdirs()
        // 同卷直接改名（秒级）
        if (src.renameTo(dst)) return@withContext true
        // 跨卷：Files.move 也会抛（EXDEV）→ 复制 + 删除源（此前注释说「退化」但实际不可用，
        // 重命名直接失败）。退化逻辑抽成独立函数，JVM 单测可直接命中这条事故路径。
        try {
            copyAndDelete(src, dst)
        } catch (_: SourceDeleteFailure) {
            throw VfsException.SourceCleanupFailed(from, to)
        }
    }

    /**
     * 跨卷 rename 的退化实现：复制（目录递归）→ 删除源。
     * 提升为 internal：跨卷环境在 CI 里难以稳定构造，单测直接调它覆盖这条路径。
     */
    internal fun copyAndDelete(src: File, dst: File): Boolean =
        when (com.u707t.panelfm.core.vfs.copyThenDeleteNoFollow(src, dst)) {
            com.u707t.panelfm.core.vfs.CopyMoveResult.NOT_COPIED -> false
            com.u707t.panelfm.core.vfs.CopyMoveResult.SOURCE_REMOVED -> true
            com.u707t.panelfm.core.vfs.CopyMoveResult.SOURCE_REMAINS -> throw SourceDeleteFailure()
        }

    private class SourceDeleteFailure : java.io.IOException("已复制但源清理失败")

    override suspend fun serverSideCopy(from: VfsUri, to: VfsUri): Boolean = withContext(env.dispatchers.io) {
        // 复制到「接收文件」卷等于把文件交给缓存清理规则（7 天 / 512 MB / 冷启动）。
        denyIncomingWrite(to)
        val src = toFile(from)
        val dst = toFile(to)
        if (dst.exists() || dst.isSymlinkNoFollow()) throw VfsException.Conflict(to)
        runCatching {
            dst.parentFile?.mkdirs()
            // ⚠️ 不能再用 Files.walk + Files.isDirectory / Files.copy（v2.8.10，审计 🟡3）：
            // 它们默认**跟随符号链接** —— 指向目录的链接会在目标处变成空目录且复制报告成功，
            // 指向文件的链接会被整份复制（体积翻倍，还可能把链接指向的私有文件搬进目标）。
            // 语义收敛到 core:vfs-api 的 copyTreeNoFollow：链接按链接复制，绝不进入链接目标。
            src.copyTreeNoFollow(dst, overwrite = true)
        }.getOrDefault(false)
    }

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader = LocalReader(toFile(uri), offset)

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
        // 编辑器 / 粘贴 / 解压 / 下载的落点都在这里：写到接收卷的请求先拒绝。
        // 用户仍可先「保存到当前窗格」再编辑，错误文案已经指向这一步。
        denyIncomingWrite(uri)
        val target = toFile(uri)
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, partNameOf(target.name))
        return LocalWriter(target, part, offset)
    }

    override suspend fun openWriteStaged(uri: VfsUri, size: Long?, offset: Long, tempUri: VfsUri): VfsWriter {
        denyIncomingWrite(uri)
        require(com.u707t.panelfm.core.vfs.isOwnedResumePart(uri, tempUri))
        val target = toFile(uri)
        target.parentFile?.mkdirs()
        return LocalWriter(target, toFile(tempUri), offset)
    }

    override suspend fun space(uri: VfsUri): SpaceInfo? = withContext(env.dispatchers.io) {
        val f = toFile(uri)
        val root = if (f.isDirectory) f else f.parentFile ?: f
        runCatching {
            val stat = StatFs(root.absolutePath)
            SpaceInfo(total = stat.totalBytes, free = stat.availableBytes)
        }.getOrNull()
    }

    override suspend fun setPermissions(uri: VfsUri, mode: Int) = withContext(env.dispatchers.io) {
        runCatching { Os.chmod(absolutePath(uri), mode) }
            .getOrElse { throw VfsException.Io("chmod 失败：${it.message}") }
    }

    override suspend fun setModified(uri: VfsUri, epochMillis: Long): Unit = withContext(env.dispatchers.io) {
        runCatching {
            java.nio.file.Files.setLastModifiedTime(
                toFile(uri).toPath(),
                java.nio.file.attribute.FileTime.fromMillis(epochMillis),
            )
        }.getOrElse { throw VfsException.Io("设置修改时间失败：${it.message}") }
        Unit
    }

    override fun close() {
        _state.value = VfsState.Idle
    }

    // ------------------------------------------------------------------ 流实现

    private inner class LocalReader(private val file: File, startOffset: Long) : VfsReader {
        private val raf: RandomAccessFile = try {
            RandomAccessFile(file, "r")
        } catch (e: Exception) {
            // 面向用户的错误文案：不要暴露原始异常（ENOTDIR / EACCES 之类对用户无意义），
            // 按 errno 给出可执行的下一步；调试细节交给 Logx。
            val reason = when {
                !file.exists() -> "文件不存在（可能已被移动或删除）"
                file.isDirectory -> "这是一个文件夹，不是文件"
                e is java.io.FileNotFoundException && (e.message?.contains("EACCES") == true) ->
                    "没有读取权限（可能需要「所有文件访问」授权）"
                else -> "无法打开文件（${e.message?.substringBefore(':')?.trim() ?: "读取失败"}）"
            }
            Logx.w("LocalVfs", "openRead failed: ${file.absolutePath}", e)
            throw VfsException.Permission("$reason：${file.name}")
        }

        private var pos: Long = startOffset

        override val size: Long = runCatching { raf.length() }.getOrDefault(-1L)
        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos
        override val lastModified: Long get() = file.lastModified()

        init {
            runCatching { raf.seek(startOffset) }
        }

        override suspend fun seek(position: Long) {
            pos = position.coerceAtLeast(0)
            raf.seek(pos)
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = raf.read(buffer, offset, length)
            if (n > 0) pos += n
            return n
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray = withContext(env.dispatchers.io) {
            // 位置读走 FileChannel.read(buffer, position)：**不改共享文件指针**。
            // 旧实现 raf.seek(position) 后不回原位 —— 与顺序 read() 混用会把后续读取位置带偏
            //（契约见 VfsStreams.readFullyAt）。
            val data = ByteArray(length)
            val buffer = java.nio.ByteBuffer.wrap(data)
            var emptyReads = 0
            while (buffer.hasRemaining()) {
                val n = raf.channel.read(buffer, position + buffer.position())
                if (n < 0) break
                if (n == 0) {
                    if (++emptyReads >= 3) break
                    continue
                }
                emptyReads = 0
            }
            val read = buffer.position()
            if (read == length) data else data.copyOf(read)
        }

        override fun close() {
            runCatching { raf.close() }
        }
    }

    private inner class LocalWriter(
        private val target: File,
        private val part: File,
        startOffset: Long,
    ) : VfsWriter {

        private val raf: RandomAccessFile = try {
            RandomAccessFile(part, "rw")
        } catch (e: Exception) {
            throw VfsException.Permission("无法写入：${part.name}（${e.message}）")
        }

        private var written: Long = 0L
        private var closed = false

        init {
            if (startOffset > 0) {
                raf.seek(startOffset)
                // 断点续传：截掉偏移之后的残留尾巴，避免最终文件比源文件长
                if (raf.length() > startOffset) runCatching { raf.setLength(startOffset) }
                written = startOffset
            } else {
                raf.setLength(0)
            }
        }

        override val writtenBytes: Long get() = written
        override val resumable: Resumability get() = Resumability.RANGE

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            raf.write(buffer, offset, length)
            written += length
        }

        override suspend fun flush() {
            runCatching { raf.fd.sync() }
        }

        /**
         * 提交只允许原子替换。即使 provider 不支持 ATOMIC_MOVE 也不能先删除旧目标：
         * 调用方可以明确报告保存失败，旧目标必须仍可恢复。
         */
        override suspend fun commit() {
            if (closed) return
            raf.close()
            closed = true
            try {
                Files.move(
                    part.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: Exception) {
                throw VfsException.Io("保存失败：${target.name}（无法原子替换，原文件已保留）", e)
            }
            Logx.d("LocalVfs", "commit ${target.absolutePath} ($written bytes)")
        }

        override suspend fun abort() {
            runCatching { raf.close() }
            closed = true
            runCatching { part.delete() }
        }

        override fun close() {
            if (!closed) runCatching { raf.close() }
        }
    }
}
