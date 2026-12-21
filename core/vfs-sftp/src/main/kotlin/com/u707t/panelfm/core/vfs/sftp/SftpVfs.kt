package com.u707t.panelfm.core.vfs.sftp

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.HostKeyStore
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.Resumability
import com.u707t.panelfm.core.vfs.SpaceInfo
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsFactory
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.partNameOf
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.deleteTolerant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.sshd.sftp.client.SftpClient
import org.apache.sshd.sftp.common.SftpConstants
import org.apache.sshd.sftp.common.SftpException
import java.io.IOException
import java.util.EnumSet

/**
 * SFTP 实现（Apache MINA SSHD）。
 *
 *  - 元数据操作走共享 channel（串行），文件传输各开独立 channel（大文件不阻塞列目录）
 *  - **上传/下载都支持按偏移读写** → 真断点续传（SFTP 的 fstat/fsetstat 天然支持）
 *  - 写文件先用 `.name.panelfm.part` 落地，commit 时服务端 rename（秒级、原子）
 *  - 主机指纹 TOFU：首次自动信任并记录，指纹变化直接拒绝并给出原因
 *  - 跳板机：堡垒机 local port forwarding（见 [SftpSession]）
 */
class SftpVfs(
    private val cfg: SftpConfig,
    private val env: VfsEnv,
    hostKeys: HostKeyStore,
) : VirtualFileSystem {

    override val id: String = "sftp:${cfg.host}:${cfg.port}:${cfg.user}"
    override val scheme: String = "sftp"
    override val label: String = "${cfg.host}:${cfg.port}"

    override val capabilities = VfsCapabilities(
        rename = true,
        serverSideCopy = false,        // SFTP 无标准服务端复制
        rangeRead = true,
        rangeWrite = true,
        resumable = Resumability.RANGE,
        permissions = true,
        specialPermissions = true,     // 协议带完整 u32 mode：SUID/SGID/粘滞位可往返
        space = false,
        symlinks = true,
        recursiveDelete = false,       // 由本实现自己递归
        touch = true,
        setModified = true,
        streamingList = false,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val session = SftpSession(cfg, env, hostKeys)

    /**
     * 元数据锁的等待上限（毫秒）= 会话数据面空闲读超时 + [META_WAIT_GRACE_MS]。
     *
     * 为什么不与 idle 取同一个值：持锁方是靠 socket 读超时才释放锁的（协程取消打断不了阻塞读），
     * 等待方若与它同一时刻到期，就会在锁**即将**释放的瞬间放弃 —— NAS 休眠唤醒、Wi-Fi 切换
     * 这类 30 秒级抖动必然踩成假失败。宽限期让「先释放、后放弃」成为常态，量级仍与
     * `FtpVfs.acquireControlLock` 的 30 秒同一档。
     *
     * 注意：超时只让**等待方**放弃（抛 `Network(TIMEOUT)`），锁继续由持锁方持有到它自己退出，
     * 这里不抢锁也不重置锁状态，避免把一个仍在跑的请求与它的 channel 拆散。
     */
    private val metaWaitMs: Long = session.dataIdleMs + META_WAIT_GRACE_MS

    override suspend fun connect() {
        _state.value = VfsState.Connecting
        try {
            session.connect()
            _state.value = VfsState.Ready
        } catch (e: Exception) {
            val msg = (e as? VfsException)?.userMessage ?: (e.message ?: "连接失败")
            _state.value = VfsState.Error(msg)
            throw if (e is VfsException) e else VfsException.Network(VfsException.Network.Kind.UNREACHABLE, msg, e)
        }
    }

    // ------------------------------------------------------------------ 元数据

    /**
     * 元数据操作的串行锁（同一时刻只有一个请求跑在共享 channel 上）。
     *
     * 等待上限见 [metaWaitMs]（与 FTP 控制连接 `FtpVfs.acquireControlLock` 同一量级，
 * 审计 16-🟡2）：
     * 断流时持锁方可能卡在阻塞读上，协程取消打断不了它；不给等待上限的话，
     * 所有后续元数据请求会一起挂在 `withLock` 里 —— `TransferTask.run()` 不返回，
     * 目标目录锁不释放，同目录的后续任务全部排队，只能杀进程。
     * 超时后让调用方以明确的网络错误结束，而不是无限等待。
     */
    private suspend fun <T> withMeta(block: suspend () -> T): T {
        withTimeoutOrNull(metaWaitMs) { session.metaMutex.lock() }
            ?: throw VfsException.Network(
                VfsException.Network.Kind.TIMEOUT,
                "SFTP 元数据操作无响应（等待 ${metaWaitMs / 1000} 秒，会话可能已断流），请重试",
            )
        try {
            return block()
        } finally {
            session.metaMutex.unlock()
        }
    }

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> =
        withMeta {
            val client = session.meta()
            withContext(env.dispatchers.vfs) {
                val entries = try {
                    client.readDir(uri.path).toList()
                } catch (e: SftpException) {
                    throw mapSftp(e, uri)
                }
                val filter = options.filter
                entries.asSequence()
                    .filter { it.filename != "." && it.filename != ".." }
                    .filter { options.showHidden || !it.filename.startsWith(".") }
                    .filter { filter.isNullOrBlank() || it.filename.contains(filter, ignoreCase = true) }
                    .map { toMeta(uri.child(it.filename), it.filename, it.attributes) }
                    .toList()
                    .let { sortFileItems(it, options.sort) }
            }
        }

    override suspend fun stat(uri: VfsUri): FileMetadata = withMeta {
        val client = session.meta()
        withContext(env.dispatchers.vfs) {
            if (uri.isRoot) {
                val attrs = runCatching { client.stat("/") }.getOrNull()
                return@withContext if (attrs != null) {
                    toMeta(uri, uri.name.ifEmpty { "/" }, attrs).copy(isDirectory = true)
                } else {
                    FileMetadata.dir(uri, "/")
                }
            }
            val attrs = try {
                client.lstat(uri.path)
            } catch (e: SftpException) {
                throw mapSftp(e, uri)
            }
            val linkTarget = if (isLink(attrs)) runCatching { client.readLink(uri.path) }.getOrNull() else null
            toMeta(uri, uri.name, attrs).copy(symlinkTarget = linkTarget)
        }
    }

    // 用 MINA 的属性便捷方法判定（内部已处理 S_IFMT 位与缺失 flags 的服务器差异）
    private fun isLink(attrs: SftpClient.Attributes): Boolean = attrs.isSymbolicLink

    private fun isDir(attrs: SftpClient.Attributes): Boolean = attrs.isDirectory

    private fun toMeta(uri: VfsUri, name: String, attrs: SftpClient.Attributes): FileMetadata {
        val dir = isDir(attrs)
        val mtime = runCatching { attrs.modifyTime?.toMillis() ?: -1L }.getOrDefault(-1L)
        return FileMetadata(
            uri = uri,
            name = name,
            isDirectory = dir,
            isSymlink = isLink(attrs),
            size = if (dir) -1L else attrs.size,
            lastModified = mtime,
            mimeType = if (dir) null else MimeTypes.of(name.substringAfterLast('.', "")),
            permissions = sftpPermissionBits(attrs),
            owner = runCatching { attrs.owner }.getOrNull(),
            group = runCatching { attrs.group }.getOrNull(),
        )
    }

    // ------------------------------------------------------------------ 写操作

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = withMeta {
        val client = session.meta()
        withContext(env.dispatchers.vfs) {
            if (parents) {
                var current = ""
                for (seg in uri.path.trim('/').split('/').filter { it.isNotEmpty() }) {
                    current = "$current/$seg"
                    var createFailure: Exception? = null
                    try {
                        client.mkdir(current)
                    } catch (e: Exception) {
                        createFailure = e
                    }
                    val existing = try {
                        client.lstat(current)
                    } catch (e: SftpException) {
                        // 「不存在」的判断走共享口径（sftpFailureKind），别再内联一份状态码比较
                        if (sftpFailureKind(e.status) == SftpFailureKind.NotFound) null else throw mapSftp(e, uri)
                    }
                    if (existing == null || !isDir(existing) || isLink(existing)) {
                        if (createFailure != null) throw mapSftp(createFailure, uri)
                        throw VfsException.Conflict(uri)
                    }
                }
            } else {
                try {
                    client.mkdir(uri.path)
                } catch (e: SftpException) {
                    throw mapSftp(e, uri)
                }
            }
            Unit
        }
    }

    override suspend fun touch(uri: VfsUri) {
        session.newChannel().use { channel ->
            withContext(env.dispatchers.vfs) {
                try {
                    channel.open(uri.path, EnumSet.of(
                        SftpClient.OpenMode.Write, SftpClient.OpenMode.Create, SftpClient.OpenMode.Exclusive,
                    )).use { }
                } catch (e: Exception) {
                    throw mapSftp(e, uri)
                }
            }
        }
    }

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?): Unit =
        withMeta {
            val client = session.meta()
            withContext(env.dispatchers.vfs) {
                // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批。
                deleteTolerant(uris, onProgress) { deleteRecursive(client, it) }
            }
        }

    private suspend fun deleteRecursive(client: SftpClient, uri: VfsUri) {
        val attrs = runCatching { client.lstat(uri.path) }.getOrNull()
        if (attrs != null && isDir(attrs) && !isLink(attrs)) {
            val children = try { client.readDir(uri.path).toList() } catch (e: Exception) { throw mapSftp(e, uri) }
            for (child in children) {
                if (child.filename == "." || child.filename == "..") continue
                deleteRecursive(client, uri.child(child.filename))
            }
            runCatching { client.rmdir(uri.path) }.getOrElse { throw mapSftp(it as? Exception ?: IOException("rmdir 失败"), uri) }
        } else {
            runCatching { client.remove(uri.path) }.getOrElse { throw mapSftp(it as? Exception ?: IOException("remove 失败"), uri) }
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = withMeta {
        val client = session.meta()
        withContext(env.dispatchers.vfs) {
            try {
                client.rename(from.path, to.path)
                true
            } catch (e: SftpException) {
                throw mapSftp(e, from)
            }
        }
    }

    override suspend fun setPermissions(uri: VfsUri, mode: Int) = withMeta {
        val client = session.meta()
        withContext(env.dispatchers.vfs) {
            try {
                // 完整 12 位：含 SUID/SGID/粘滞（0o4000/0o2000/0o1000），只剥掉文件类型位。
                // 旧实现读侧 `and 0x1FF` 会先丢特殊位，用户按「看到的 0755」点确定就静默改坏 4755。
                client.setStat(uri.path, SftpClient.Attributes().apply { permissions = mode and 0xFFF })
            } catch (e: SftpException) {
                throw mapSftp(e, uri)
            }
        }
    }

    /** MT「保留文件时间」：SFTP 的 mtime 走 setStat（SSH_FXP_SETSTAT）。 */
    override suspend fun setModified(uri: VfsUri, epochMillis: Long) = withMeta {
        val client = session.meta()
        withContext(env.dispatchers.vfs) {
            try {
                client.setStat(
                    uri.path,
                    SftpClient.Attributes().modifyTime(
                        java.nio.file.attribute.FileTime.fromMillis(epochMillis)
                    ),
                )
            } catch (e: SftpException) {
                throw mapSftp(e, uri)
            }
        }
    }

    /** 容量：SFTP 需要 statvfs@openssh.com 扩展，M4.1 再补；当前如实返回 null */
    override suspend fun space(uri: VfsUri): SpaceInfo? = null

    // ------------------------------------------------------------------ 流

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader = SftpReader(uri, offset)

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter = SftpWriter(uri, offset)

    override suspend fun openWriteStaged(uri: VfsUri, size: Long?, offset: Long, tempUri: VfsUri): VfsWriter {
        require(com.u707t.panelfm.core.vfs.isOwnedResumePart(uri, tempUri))
        return SftpWriter(uri, offset, tempUri)
    }

    override fun close() {
        session.close()
        _state.value = VfsState.Idle
    }

    // ------------------------------------------------------------------ 错误映射

    private fun mapSftp(e: Exception, uri: VfsUri): VfsException {
        // 状态码有明确语义时按协议口径（不存在 / 没权限 / 冲突 / 空间不足）
        (e as? SftpException)?.let { sftpStatusFailure(it.status, uri)?.let { failure -> return failure } }
        return when (e) {
            is VfsException -> e
            is IOException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "SFTP 错误", e)
            else -> VfsException.ProtocolError(e.message ?: "SFTP 错误", e)
        }
    }

    /** 读流失败 → 会话 [VfsState.Error]（只对网络类失败；认证 / 配额 / 不存在不动会话状态）。 */
    private fun publishReadFailure(failure: VfsException) {
        if (failure !is VfsException.Network) return
        _state.value = VfsState.Error(
            failure.message?.takeIf { it.isNotBlank() } ?: failure.userMessage,
        )
    }

    /** 读到字节 → 从 Error 恢复 Ready（Idle / Connecting 保持不变）。 */
    private fun markReadSuccess() {
        if (_state.value is VfsState.Error) _state.value = VfsState.Ready
    }

    /** 随机访问读：独立 channel + handle，按 offset 读（天然支持续传与流媒体）。 */
    private inner class SftpReader(private val uri: VfsUri, startOffset: Long) : VfsReader {

        private var channel: SftpClient? = null
        private var handle: SftpClient.CloseableHandle? = null
        private var pos: Long = startOffset

        override var size: Long? = null
            private set

        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            pos = position.coerceAtLeast(0)
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = try {
                ensureOpen()
                withContext(env.dispatchers.vfs) {
                    channel!!.read(handle!!, pos, buffer, offset, length)
                }
            } catch (e: Exception) {
                // 原始 channel 异常不能直接抛给 UI：归一成中文文案并同步会话状态
                throw readFailure(e)
            }
            if (n > 0) {
                pos += n
                markReadSuccess()
            }
            return n
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray {
            val bytes = try {
                withContext(env.dispatchers.vfs) {
                    ensureOpen()
                    val out = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = channel!!.read(handle!!, position + read, out, read, length - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read == length) out else out.copyOf(read)
                }
            } catch (e: Exception) {
                throw readFailure(e)
            }
            if (bytes.isNotEmpty()) markReadSuccess()
            return bytes
        }

        /** 读异常归一 + 同步会话状态（状态码语义 / 认证 / 配额等原样保留）。 */
        private fun readFailure(e: Exception): VfsException =
            sftpReadFailure(e, uri).also { publishReadFailure(it) }

        private suspend fun ensureOpen() {
            if (handle != null) return
            val ch = session.newChannel()
            channel = ch
            handle = try {
                withContext(env.dispatchers.vfs) { ch.open(uri.path, EnumSet.of(SftpClient.OpenMode.Read)) }
            } catch (e: Exception) {
                runCatching { ch.close() }
                channel = null
                throw mapSftp(e, uri)
            }
            if (size == null) {
                // 用自己的 channel + handle 做 fstat（SSH_FXP_FSTAT），不要借共享的 meta channel：
                // meta channel 上的每个请求都必须持 session.metaMutex 串行，这里不持锁去 stat，
                // 会与列表 / stat 的请求交错、回复错配（共享 channel 的回复靠顺序匹配）。
                size = runCatching { withContext(env.dispatchers.vfs) { ch.stat(handle!!).size } }
                    .onFailure { Logx.d("SftpVfs", "fstat 失败，size 未知：${uri.path}：${it.message}") }
                    .getOrNull()?.takeIf { it >= 0 }
            }
        }

        override fun close() {
            runCatching { handle?.close() }
            runCatching { channel?.close() }
            handle = null
            channel = null
        }
    }

    /** 随机访问写：先写 `.name.panelfm.part`，commit 时服务端 rename。 */
    private inner class SftpWriter(
        private val target: VfsUri,
        private val startOffset: Long,
        private val partUri: VfsUri = target.parent?.child(partNameOf(target.name)) ?: target,
    ) : VfsWriter {

        private var channel: SftpClient? = null
        private var handle: SftpClient.CloseableHandle? = null
        private var written: Long = startOffset
        private var finished = false

        override val writtenBytes: Long get() = written
        override val resumable: Resumability get() = Resumability.RANGE

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureOpen()
            withContext(env.dispatchers.vfs) {
                channel!!.write(handle!!, written, buffer, offset, length)
            }
            written += length
        }

        override suspend fun flush() = Unit

        override suspend fun commit() {
            if (finished) return
            // 0 字节写入也必须真实创建 part。失败不能转换成 channel=null 的成功空操作。
            ensureOpen()
            val ch = checkNotNull(channel) { "SFTP 写入通道未打开" }
            try {
                withContext(env.dispatchers.vfs) {
                    checkNotNull(handle).close()
                    handle = null
                    ch.rename(partUri.path, target.path, SftpClient.CopyMode.Overwrite)
                }
                finished = true
            } catch (e: Exception) {
                // 保留 channel 给 abort 清除 part；失败后不得再次打开并截断 part。
                throw mapSftp(e, target)
            } finally {
                if (finished) {
                    runCatching { ch.close() }
                    channel = null
                }
            }
            Logx.d("SftpVfs", "commit ${target.path} ($written bytes)")
        }

        override suspend fun abort() {
            finished = true
            runCatching { handle?.close() }
            runCatching { channel?.remove(partUri.path) }
            runCatching { channel?.close() }
            handle = null
            channel = null
        }

        override fun close() {
            runCatching { handle?.close() }
            runCatching { channel?.close() }
        }

        private suspend fun ensureOpen() {
            if (handle != null) return
            val ch = session.newChannel()
            channel = ch
            val modes = EnumSet.of(SftpClient.OpenMode.Write, SftpClient.OpenMode.Create)
            if (startOffset == 0L) modes.add(SftpClient.OpenMode.Truncate)
            handle = try {
                withContext(env.dispatchers.vfs) {
                    ch.open(partUri.path, modes).also { opened ->
                        try {
                            if (startOffset > 0) ch.setStat(opened, SftpClient.Attributes().size(startOffset))
                        } catch (e: Exception) { opened.close(); throw e }
                    }
                }
            } catch (e: Exception) {
                runCatching { ch.close() }
                channel = null
                throw mapSftp(e, partUri)
            }
        }
    }

    class Factory(private val hostKeys: HostKeyStore) : VfsFactory {
        override val scheme: String get() = "sftp"

        override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
            SftpVfs(SftpConfig.from(config, secret, env.timeoutMs), env, hostKeys)
    }
}

/**
 * 元数据锁相对会话读超时的宽限（毫秒）。
 *
 * 让持锁方先因读超时失败并释放锁，等待方再放弃：同值会在「锁即将释放」的瞬间判定失败。
 */
private const val META_WAIT_GRACE_MS = 7_000L

/**
 * SFTP 权限位 → [com.u707t.panelfm.core.vfs.FileMetadata.permissions]。
 *
 * **必须保留 12 位**（含 SUID 0o4000 / SGID 0o2000 / 粘滞 0o1000）：旧实现 `and 0x1FF` 只剩 9 位，
 * 用户在权限对话框看到 0755、直接点确定，`setStat` 就把服务器上的 4755 清成了 0755，
 * 界面还报「权限已修改」。协议里 mode 是完整 u32，没有任何理由丢位。
 *
 * @return 权限位；为 0 或取不到时返回 `null`（调用方据此不显示权限列）
 */
internal fun sftpPermissionBits(attrs: SftpClient.Attributes): Int? =
    runCatching { attrs.permissions and 0xFFF }.getOrNull()?.takeIf { it != 0 }

/**
 * SFTP 状态码的语义类别（**两个入口共用**：`SftpVfs` 的文件操作与 `SftpSession` 的会话 / 通道）。
 *
 * 只有这里一份「状态码 → 语义」的定义，两边再各自渲染文案，避免改一处忘另一处
 * （旧实现里 `SftpSession.mapError` 与 `SftpVfs.mapSftp` 是两套判断）。
 */
internal enum class SftpFailureKind { NotFound, Permission, Conflict, Quota }

/** 状态码 → 语义类别；`null` = 该状态码没有更细语义（按普通错误处理）。 */
internal fun sftpFailureKind(status: Int): SftpFailureKind? = when (status) {
    SftpConstants.SSH_FX_NO_SUCH_FILE, SftpConstants.SSH_FX_NO_SUCH_PATH -> SftpFailureKind.NotFound
    SftpConstants.SSH_FX_PERMISSION_DENIED -> SftpFailureKind.Permission
    SftpConstants.SSH_FX_FILE_ALREADY_EXISTS -> SftpFailureKind.Conflict
    SftpConstants.SSH_FX_NO_SPACE_ON_FILESYSTEM, SftpConstants.SSH_FX_QUOTA_EXCEEDED -> SftpFailureKind.Quota
    else -> null
}

/**
 * SFTP 状态码 → 统一异常；状态码没有明确语义时返回 `null`（交给调用方按异常类型判断）。
 *
 * 抽成顶层纯函数是为了让「读流失败」与普通操作共用同一套状态口径：不存在的文件不能因为
 * 发生在 `read()` 里就变成网络错误。
 */
internal fun sftpStatusFailure(status: Int, uri: VfsUri): VfsException? =
    when (sftpFailureKind(status)) {
        SftpFailureKind.NotFound -> VfsException.NotFound(uri)
        SftpFailureKind.Permission -> VfsException.Permission("没有权限：${uri.displayPath}")
        SftpFailureKind.Conflict -> VfsException.Conflict(uri)
        SftpFailureKind.Quota -> VfsException.Quota("服务器空间不足")
        null -> null
    }

/**
 * 读流异常 → 统一口径（与 WebDAV `DavReader` 一致；S3 / SFTP / SMB / FTP 各有一份，改动请同步）。
 *
 * `TransferTask` 用 `(e as? VfsException)?.userMessage ?: e.message` 生成失败原因：
 * 旧实现把 `channel.read(...)` 的原始 IOException 直接抛出去，用户看到「Connection reset」
 * 这类英文 socket 文案，顶部会话状态还停在「就绪」。
 *
 * 规则：取消原样透传；状态码 / 已是 [VfsException] 的语义先保留；超时 →
 * [VfsException.Network.Kind.TIMEOUT]，其余 IO → UNREACHABLE，文案「读取中断：…，可重试」；
 * 非 IO 的意外异常 → 协议错误（不冒充网络问题）。
 */
internal fun sftpReadFailure(e: Exception, uri: VfsUri): VfsException {
    if (e is kotlinx.coroutines.CancellationException) throw e
    if (e is VfsException) return e
    if (e is SftpException) sftpStatusFailure(e.status, uri)?.let { return it }
    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    if (e is java.net.SocketTimeoutException || detail.contains("timed out", ignoreCase = true)) {
        return VfsException.Network(VfsException.Network.Kind.TIMEOUT, "读取中断：$detail，可重试", e)
    }
    if (e is IOException) {
        return VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "读取中断：$detail，可重试", e)
    }
    return VfsException.ProtocolError("读取中断：$detail", e)
}
