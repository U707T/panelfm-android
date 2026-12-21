package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mserref.NtStatus
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.File
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** Creates every SMB path component and requires a directory check after each create attempt. */
internal fun createSmbParentsChecked(
    path: String,
    createDirectory: (String) -> Unit,
    isDirectory: (String) -> Boolean,
    fail: (String, Exception) -> Nothing,
) {
    var current = ""
    for (seg in path.split('\\').filter { it.isNotEmpty() }) {
        current = if (current.isEmpty()) seg else "$current\\$seg"
        val createFailure = try {
            createDirectory(current)
            null
        } catch (e: Exception) {
            e
        }
        val exists = try {
            isDirectory(current)
        } catch (e: Exception) {
            fail(current, e)
        }
        if (!exists) fail(current, createFailure ?: IllegalStateException("SMB未创建目录：$current"))
    }
}

/**
 * SMB2/3 实现（SMBJ）。
 *
 * 路径模型：`smb://host/share/a/b.txt` → authority = host[:port]，path = `/share/a/b.txt`。
 * - 协议协商：3.1.1 → 3.0.2 → 2.1（SMBJ 自动）
 * - NTLMv2（domain\\user），SMB3 加密如服务器要求则自动启用
 * - 偏移读写及临时文件提交；DFS 关闭以避免 JNA 本地库依赖
 */
class SmbVfs(
    private val cfg: SmbConfig,
    private val env: VfsEnv,
) : VirtualFileSystem {

    override val id: String = "smb:${cfg.host}:${cfg.port}:${cfg.user}"
    override val scheme: String = "smb"
    override val label: String = "${cfg.host}:${cfg.port}"

    override val capabilities = VfsCapabilities(
        rename = true,
        serverSideCopy = false,
        rangeRead = true,
        rangeWrite = true,
        resumable = Resumability.RANGE,
        permissions = false,
        space = false,
        symlinks = false,
        recursiveDelete = false,
        touch = true,
        setModified = true,        // SMB2 SET_INFO 的 BasicInfo（FileBasicInfo）
        streamingList = false,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val mutex = Mutex()
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    // 并发容器：commit / abort 不在 mutex 内调 shareOf，普通 map 会有 CME 与「同名共享开两次」。
    private val shareCache = java.util.concurrent.ConcurrentHashMap<String, DiskShare>()

    override suspend fun connect() {
        _state.value = VfsState.Connecting
        try {
            // 与其余入口共用 mutex：并发首开（双窗格 / 重连兜底）只建一次连接——
            // 旧实现无锁会双连并覆盖 client/connection/session（泄漏一个连接）
            mutex.withLock { withContext(env.dispatchers.vfs) { connectBlocking() } }
            _state.value = VfsState.Ready
        } catch (e: Exception) {
            val msg = (e as? VfsException)?.userMessage ?: (e.message ?: "连接失败")
            _state.value = VfsState.Error(msg)
            throw if (e is VfsException) e else mapError(e, "连接失败")
        }
    }

    private fun connectBlocking() {
        client?.let { if (connection?.isConnected == true) return }
        val smbConfig = SmbjConfig.builder()
            .withDfsEnabled(false)                       // 关闭 DFS：避免 JNA 本地库依赖
            .withTimeout(cfg.timeoutMs, TimeUnit.MILLISECONDS)
            .withSoTimeout(cfg.timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val c = SMBClient(smbConfig)
        val conn = try {
            c.connect(cfg.host, cfg.port)                 // SMBJ 直接返回 Connection
        } catch (e: Exception) {
            runCatching { c.close() }
            throw mapError(e, "无法连接 ${cfg.host}:${cfg.port}")
        }
        val auth = if (cfg.user.isBlank()) {
            AuthenticationContext.anonymous()
        } else {
            AuthenticationContext(cfg.user, cfg.password?.toCharArray() ?: CharArray(0), cfg.domain.ifBlank { null })
        }
        val sess = try {
            conn.authenticate(auth)
        } catch (e: Exception) {
            runCatching { conn.close() }
            runCatching { c.close() }
            throw VfsException.Auth("SMB 认证失败：${e.message}")
        }
        client = c
        connection = conn
        session = sess
        // 旧连接上的共享必须真正关掉：否则重连后那份 DiskShare 既不在 map 里（close() 遍历不到），
        // 也没人再引用它 —— 每次重连泄漏一个共享句柄。
        shareCache.values.forEach { old -> runCatching { old.close() } }
        shareCache.clear()
        Logx.i("SmbVfs", "connected ${cfg.user}@${cfg.host}:${cfg.port} (domain=${cfg.domain})")
    }

    /**
     * 打开（或复用）共享。
     *
     * `computeIfAbsent` 让「检查 + 打开 + 落表」对同一个共享名原子化：并发首开只会
     * `connectShare` 一次，不会出现后写覆盖前写、多出来的 [DiskShare] 永不 close。
     */
    private fun shareOf(shareName: String): DiskShare {
        shareCache[shareName]?.let { return it }
        val sess = session ?: throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SMB 会话已关闭")
        return shareCache.computeIfAbsent(shareName) {
            try {
                sess.connectShare(it) as? DiskShare
                    ?: throw VfsException.ProtocolError("不是磁盘共享：$it")
            } catch (e: Exception) {
                throw mapError(e, "打开共享失败：$it")
            }
        }
    }

    /** `/share/a/b` → (share, "a\\b")；根路径且无默认共享时抛出引导文案（见 [NO_SHARE_MESSAGE]）。 */
    private fun split(uri: VfsUri): Pair<String, String> =
        splitSmbPath(uri.path, cfg.defaultShare) ?: throw VfsException.ProtocolError(NO_SHARE_MESSAGE)

    // ------------------------------------------------------------------ 列表

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> = mutex.withLock {
        connectIfNeeded()
        // 根路径 + 未配置共享名：给出可执行引导。旧实现 `split()` 先抛，「或用 /共享名 进入」
        // 的文案是死代码，用户只会拿到一句「协议错误」
        val (shareName, rel) = splitSmbPath(uri.path, cfg.defaultShare)
            ?: throw VfsException.Unsupported(NO_SHARE_MESSAGE)
        withContext(env.dispatchers.vfs) {
            val share = shareOf(shareName)
            val entries = try {
                share.list(rel)
            } catch (e: Exception) {
                throw mapError(e, "列目录失败：${uri.displayPath}", uri)
            }
            val filter = options.filter
            entries.asSequence()
                .filter { it.fileName != "." && it.fileName != ".." }
                .filter { options.showHidden || !it.fileName.startsWith(".") }
                .filter { filter.isNullOrBlank() || it.fileName.contains(filter, ignoreCase = true) }
                .map { toMeta(uri, it) }
                .toList()
                .let { sortFileItems(it, options.sort) }
        }
    }

    private fun toMeta(parent: VfsUri, info: FileIdBothDirectoryInformation): FileMetadata {
        val attrs = info.fileAttributes                       // long 位掩码
        val isDir = (attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
        val uri = parent.child(info.fileName)
        return FileMetadata(
            uri = uri,
            name = info.fileName,
            isDirectory = isDir,
            size = if (isDir) -1L else info.endOfFile,
            lastModified = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(-1L),
            mimeType = if (isDir) null else MimeTypes.of(info.fileName.substringAfterLast('.', "")),
        )
    }

    // ------------------------------------------------------------------ 元数据

    override suspend fun stat(uri: VfsUri): FileMetadata = mutex.withLock {
        connectIfNeeded()
        // 根 + 未配置共享名：返回目录快照（导航可停靠）；进入它时由 list() 给「填写共享名」引导
        val split = splitSmbPath(uri.path, cfg.defaultShare)
            ?: return@withLock FileMetadata.dir(uri, "/")
        val (shareName, rel) = split
        withContext(env.dispatchers.vfs) {
            val share = shareOf(shareName)
            if (rel.isEmpty()) return@withContext FileMetadata.dir(uri, shareName)
            val info = try {
                share.getFileInformation(rel)
            } catch (e: Exception) {
                throw mapError(e, "读取属性失败", uri)
            }
            val std = info.standardInformation
            val isDir = std.isDirectory
            FileMetadata(
                uri = uri,
                name = uri.name,
                isDirectory = isDir,
                size = if (isDir) -1L else std.endOfFile,
                lastModified = runCatching { info.basicInformation.lastWriteTime.toEpochMillis() }.getOrDefault(-1L),
                mimeType = if (isDir) null else MimeTypes.of(uri.name.substringAfterLast('.', "")),
            )
        }
    }

    // ------------------------------------------------------------------ 写操作

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = mutex.withLock {
        connectIfNeeded()
        val (shareName, rel) = split(uri)
        if (rel.isEmpty()) return@withLock
        withContext(env.dispatchers.vfs) {
            val share = shareOf(shareName)
            if (parents) {
                createSmbParentsChecked(
                    path = rel,
                    createDirectory = share::mkdir,
                    isDirectory = share::folderExists,
                    fail = { current, e ->
                        if (e is IllegalStateException) {
                            throw VfsException.Io("创建目录失败：$current", e)
                        }
                        throw mapError(e, "创建目录失败：$current", uri)
                    },
                )
            } else {
                try {
                    share.mkdir(rel)
                } catch (e: Exception) {
                    throw mapError(e, "创建目录失败", uri)
                }
            }
        }
    }

    override suspend fun touch(uri: VfsUri) {
        mutex.withLock {
            connectIfNeeded()
            val (shareName, rel) = split(uri)
            withContext(env.dispatchers.vfs) {
                try {
                    shareOf(shareName).openFile(
                        rel, EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                    ).use { }
                } catch (e: Exception) { throw mapError(e, "创建文件失败", uri) }
            }
        }
    }

    /** MT「保留文件时间」：SMB2 SET_INFO（FileBasicInformation.LastWriteTime）。 */
    override suspend fun setModified(uri: VfsUri, epochMillis: Long): Unit = mutex.withLock {
        connectIfNeeded()
        val (shareName, rel) = split(uri)
        withContext(env.dispatchers.vfs) {
            val share = shareOf(shareName)
            val handle = try {
                openHandle(share, rel, write = true)
            } catch (e: Exception) {
                throw mapError(e, "设置修改时间失败", uri)
            }
            try {
                handle.setFileInformation(
                    com.hierynomus.msfscc.fileinformation.FileBasicInformation(
                        com.hierynomus.msfscc.fileinformation.FileBasicInformation.DONT_SET,
                        com.hierynomus.msfscc.fileinformation.FileBasicInformation.DONT_SET,
                        com.hierynomus.msdtyp.FileTime.ofEpochMillis(epochMillis),
                        com.hierynomus.msfscc.fileinformation.FileBasicInformation.DONT_SET,
                        0L,
                    )
                )
            } catch (e: Exception) {
                throw mapError(e, "设置修改时间失败", uri)
            } finally {
                runCatching { handle.close() }
            }
        }
    }

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = mutex.withLock {
        connectIfNeeded()
        withContext(env.dispatchers.vfs) {
            // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批。
            deleteTolerant(uris, onProgress) { u ->
                val (shareName, rel) = split(u)
                deleteRecursive(shareOf(shareName), rel, u)
            }
        }
    }

    private fun deleteRecursive(share: DiskShare, rel: String, uri: VfsUri) {
        if (rel.isEmpty()) throw VfsException.Permission("不能删除共享根目录")
        val isDir = runCatching { share.folderExists(rel) }.getOrDefault(false)
        if (isDir) {
            share.list(rel).filter { isSmbChildName(it.fileName) }.forEach { child ->
                deleteRecursive(share, "$rel\\${child.fileName}", uri.child(child.fileName))
            }
            runCatching { share.rmdir(rel, false) }.getOrElse { throw mapError(it, "删除目录失败：$rel", uri) }
        } else {
            runCatching { share.rm(rel) }.getOrElse { throw mapError(it, "删除文件失败：$rel", uri) }
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = mutex.withLock {
        connectIfNeeded()
        val (shareFrom, relFrom) = split(from)
        val (shareTo, relTo) = split(to)
        if (shareFrom != shareTo) return@withLock false
        withContext(env.dispatchers.vfs) {
            val share = shareOf(shareFrom)
            // 目录必须按目录打开（FILE_NON_DIRECTORY_FILE 会让目录改名必失败）；
            // 源不存在时用 FILE_OPEN 直接报错——绝不能 FILE_OPEN_IF（会凭空造一个空文件再改名）
            val isDir = runCatching { share.folderExists(relFrom) }.getOrDefault(false)
            val handle = try {
                openEntry(share, relFrom, write = true, forDirectory = isDir, forRename = true)
            } catch (e: Exception) {
                throw mapError(e, "重命名失败", from)
            }
            handle.use {
                runCatching { it.rename(relTo, false) }
                    .getOrElse { e -> throw mapError(e, "重命名失败", to) }
            }
            true
        }
    }

    override suspend fun space(uri: VfsUri): SpaceInfo? = runCatching {
        mutex.withLock {
            connectIfNeeded()
            val (shareName, _) = split(uri)
            withContext(env.dispatchers.vfs) {
                val info = shareOf(shareName).shareInformation
                SpaceInfo(total = info.totalSpace, free = info.freeSpace)
            }
        }
    }.getOrNull()

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader = SmbReader(uri, offset)

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter = SmbWriter(uri, offset)

    override suspend fun openWriteStaged(uri: VfsUri, size: Long?, offset: Long, tempUri: VfsUri): VfsWriter {
        require(com.u707t.panelfm.core.vfs.isOwnedResumePart(uri, tempUri))
        return SmbWriter(uri, offset, tempUri)
    }

    override fun close() {
        runCatching { shareCache.values.forEach { it.close() } }
        shareCache.clear()
        runCatching { session?.close() }
        runCatching { connection?.close() }
        runCatching { client?.close() }
        session = null
        connection = null
        client = null
        _state.value = VfsState.Idle
    }

    // ------------------------------------------------------------------ 内部

    private fun connectIfNeeded() {
        if (connection?.isConnected != true) connectBlocking()
    }

    private fun openHandle(
        share: DiskShare,
        rel: String,
        write: Boolean,
        /** false = 目标必须已存在（FILE_OPEN）——重命名等场景不允许「不存在就造一个」 */
        createIfMissing: Boolean = false,
        forRename: Boolean = false,
    ): File = openEntry(share, rel, write, createIfMissing = createIfMissing, forRename = forRename) as File

    private fun openEntry(
        share: DiskShare,
        rel: String,
        write: Boolean,
        forDirectory: Boolean = false,
        createIfMissing: Boolean = false,
        forRename: Boolean = false,
    ): DiskEntry {
        val access = smbAccess(write, forRename)
        // 续写时不能截断：FILE_OPEN_IF 保留已有内容，由调用方按偏移写
        val disposition = if (write && createIfMissing) SMB2CreateDisposition.FILE_OPEN_IF else SMB2CreateDisposition.FILE_OPEN
        val options = if (forDirectory) EnumSet.of(SMB2CreateOptions.FILE_DIRECTORY_FILE) else EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
        return if (forDirectory) {
            share.openDirectory(rel, access, null, SMB2ShareAccess.ALL, disposition, options)
        } else share.openFile(rel, access, null, SMB2ShareAccess.ALL, disposition, options)
    }

    /**
     * 原生 SMB 异常 → 统一异常。
     *
     * @param uri 出错的**具体路径**（有就一定要传）。[VfsException.NotFound] /
     *   [VfsException.Conflict] 的文案由 uri 生成：旧实现拿共享根伪造（`smb://host/`），
     *   名字部分是空的，用户只看到「文件不存在：」「已存在同名项：」后面什么都没有。
     *   `null` = 路径未知（连接 / 打开共享等认证阶段）。
     */
    private fun mapError(e: Throwable, prefix: String, uri: VfsUri? = null): VfsException = when (e) {
        is VfsException -> e
        is com.hierynomus.mssmb2.SMBApiException -> smbStatusFailure(e.status, prefix, uri, unknownPathUri())
        is java.net.UnknownHostException -> VfsException.Network(VfsException.Network.Kind.DNS, "$prefix：域名解析失败")
        is java.net.ConnectException -> VfsException.Network(VfsException.Network.Kind.REFUSED, "$prefix：连接被拒绝")
        is java.net.SocketTimeoutException -> VfsException.Network(VfsException.Network.Kind.TIMEOUT, "$prefix：连接超时")
        is IOException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$prefix：${e.message}", e)
        else -> VfsException.ProtocolError("$prefix：${e.message}", e)
    }

    /** 路径未知时兜底用的共享根（仅用于让文案不为空）。 */
    private fun unknownPathUri(): VfsUri = VfsUri.of("smb", cfg.host, "/")

    // ------------------------------------------------------------------ 读流错误口径

    /** 读流失败 → 会话 [VfsState.Error]（只对网络类失败；认证 / 配额 / 锁定不动会话状态）。 */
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

    /** 偏移读：独立 handle，可 seek（流媒体 / 断点续传） */
    private inner class SmbReader(private val uri: VfsUri, startOffset: Long) : VfsReader {

        private var file: File? = null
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
                    val tmp = ByteArray(length)
                    val read = file!!.read(tmp, pos)
                    if (read > 0) System.arraycopy(tmp, 0, buffer, offset, read)
                    read
                }
            } catch (e: Exception) {
                // 原始 IOException / NtStatus 不能直接抛给 UI：归一成中文文案并同步会话状态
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
                        val chunk = ByteArray(length - read)
                        val n = file!!.read(chunk, position + read)
                        if (n <= 0) break
                        System.arraycopy(chunk, 0, out, read, n)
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

        /** 读异常归一 + 同步会话状态（认证 / 配额 / 锁定等已有语义原样保留）。 */
        private fun readFailure(e: Throwable): VfsException =
            smbReadFailure(e, uri, unknownPathUri()).also { publishReadFailure(it) }

        private suspend fun ensureOpen() {
            if (file != null) return
            mutex.withLock {
                connectIfNeeded()
                val (shareName, rel) = split(uri)
                withContext(env.dispatchers.vfs) {
                    file = openHandle(shareOf(shareName), rel, write = false)
                    size = runCatching { shareOf(shareName).getFileInformation(rel).standardInformation.endOfFile }.getOrNull()
                }
            }
        }

        override fun close() {
            runCatching { file?.close() }
            file = null
        }
    }

    /** 偏移写：先写 `.name.panelfm.part`，commit 时 rename */
    private inner class SmbWriter(
        private val target: VfsUri,
        private val startOffset: Long,
        private val staging: VfsUri? = null,
    ) : VfsWriter {

        private var file: File? = null
        private var written: Long = startOffset
        private var finished = false

        private val partRel: Pair<String, String> by lazy {
            staging?.let { return@lazy split(it) }
            val (share, rel) = split(target)
            val name = rel.substringAfterLast('\\', rel)
            val dir = rel.removeSuffix(name)
            share to (dir + partNameOf(name))
        }

        override val writtenBytes: Long get() = written
        override val resumable: Resumability get() = Resumability.RANGE

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureOpen()
            withContext(env.dispatchers.vfs) {
                val chunk = ByteArray(length)
                System.arraycopy(buffer, offset, chunk, 0, length)
                file!!.write(chunk, written)
            }
            written += length
        }

        override suspend fun flush() = Unit

        override suspend fun commit() {
            if (finished) return
            ensureOpen()
            finished = true
            val handle = file
            file = null
            withContext(env.dispatchers.vfs) {
                runCatching { handle?.close() }
                val (shareName, partPath) = partRel
                val (_, targetPath) = split(target)
                val share = shareOf(shareName)
                // ensureOpen also creates empty uploads; commit requires DELETE access for rename.
                val tmp = openHandle(share, partPath, write = true, forRename = true)
                tmp.use { it.rename(targetPath, true) }
            }
        }

        override suspend fun abort() {
            finished = true
            val handle = file
            file = null
            withContext(env.dispatchers.vfs) {
                runCatching { handle?.close() }
                val (shareName, partPath) = partRel
                runCatching { shareOf(shareName).rm(partPath) }
            }
        }

        override fun close() {
            runCatching { file?.close() }
        }

        private suspend fun ensureOpen() {
            if (file != null) return
            mutex.withLock {
                connectIfNeeded()
                val (shareName, partPath) = partRel
                withContext(env.dispatchers.vfs) {
                    val share = shareOf(shareName)
                    // Truncate stale tails at the exact resume offset, including a fresh zero-byte upload.
                    file = openHandle(share, partPath, write = true, createIfMissing = true)
                    try {
                        file!!.setLength(startOffset)
                    } catch (e: Exception) {
                        file?.close()
                        file = null
                        throw e
                    }
                }
            }
        }
    }

    class Factory : VfsFactory {
        override val scheme: String get() = "smb"

        override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
            SmbVfs(SmbConfig.from(config, secret, env.timeoutMs), env)
    }
}

internal fun isSmbChildName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name

/**
 * SMB 的 NtStatus → 统一异常（纯逻辑，便于纯 JVM 单测；见 `SmbErrorMappingTest`）。
 *
 * @param uri 出错的**具体路径**。旧实现把所有 NotFound / Conflict 都伪造在共享根上，
 *   `VfsException.NotFound` 的文案就变成「文件不存在：/」，用户看不出是哪个文件。
 * @param fallback 路径未知（连接 / 打开共享等认证阶段）时的兜底 URI，避免文案为空。
 *
 * ACCESS_DENIED 分两种口径：已知路径 → 该文件 / 目录没权限（[VfsException.Permission]）；
 * 路径未知（认证阶段）→ [VfsException.Auth]。否则用户会被引去反复重输密码。
 */
internal fun smbStatusFailure(
    status: NtStatus,
    prefix: String,
    uri: VfsUri?,
    fallback: VfsUri,
): VfsException = when (status) {
    NtStatus.STATUS_LOGON_FAILURE -> VfsException.Auth("$prefix：认证失败，请检查用户名 / 密码")
    NtStatus.STATUS_ACCESS_DENIED -> if (uri != null) {
        VfsException.Permission("$prefix：没有访问权限（${uri.displayPath}）")
    } else {
        VfsException.Auth("$prefix：认证/权限被拒绝")
    }
    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
    -> VfsException.NotFound(uri ?: fallback)
    NtStatus.STATUS_OBJECT_NAME_COLLISION -> VfsException.Conflict(uri ?: fallback)
    NtStatus.STATUS_DISK_FULL -> VfsException.Quota("共享空间不足")
    else -> VfsException.ProtocolError("$prefix：$status")
}

/**
 * 读流异常 → 统一口径（与 WebDAV `DavReader` 一致；S3 / SFTP / SMB / FTP 各有一份，改动请同步）。
 *
 * `TransferTask` 用 `(e as? VfsException)?.userMessage ?: e.message` 生成失败原因：
 * 旧实现把 `file.read(...)` 的原始 IOException / smbj 异常直接抛出去，用户看到的是
 * 「Connection reset」这类英文 socket 文案，顶部会话状态还停在「就绪」。
 *
 * 规则：取消原样透传；已是 [VfsException]（认证 / 配额 / 锁定 / 不存在）原样返回；
 * 超时 → [VfsException.Network.Kind.TIMEOUT]，其余 IO → UNREACHABLE，文案「读取中断：…，可重试」；
 * 非 IO 的意外异常 → 协议错误（不冒充网络问题）。
 *
 * 纯函数，无 Android 依赖 —— 可纯 JVM 单测（见 `SmbErrorMappingTest`）。
 */
internal fun smbReadFailure(e: Throwable, uri: VfsUri, fallback: VfsUri): VfsException {
    if (e is kotlinx.coroutines.CancellationException) throw e
    if (e is VfsException) return e
    // NtStatus 有明确语义（没权限 / 锁定 / 空间不足 / 不存在）：按协议口径，绝不归成网络错误
    if (e is com.hierynomus.mssmb2.SMBApiException) {
        return smbStatusFailure(e.status, "读取失败", uri, fallback)
    }
    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    if (e is java.net.SocketTimeoutException || detail.contains("timed out", ignoreCase = true)) {
        return VfsException.Network(VfsException.Network.Kind.TIMEOUT, "读取中断：$detail，可重试", e)
    }
    if (e is IOException) {
        return VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "读取中断：$detail，可重试", e)
    }
    return VfsException.ProtocolError("读取中断：$detail", e)
}

internal fun smbAccess(write: Boolean, forRename: Boolean): EnumSet<AccessMask> =
    EnumSet.of(AccessMask.GENERIC_READ).apply {
        if (write) add(AccessMask.GENERIC_WRITE)
        if (forRename) add(AccessMask.DELETE)
    }

/** 根路径 + 未配置默认共享时的引导文案（list / stat / 其余操作共用一条）。 */
private const val NO_SHARE_MESSAGE =
    "请在连接设置里填写「共享名」（如 public / media / 共享），或在地址里用 /共享名 进入"

/**
 * SMB 路径切分：`/share/a/b` → (share, "a\\b")。
 *
 * 抽成纯函数以便单测；也修正了旧实现里「根 + 无共享名」分支在 split() 抛错之后、
 * 永远不可达的问题（第 6 批 🟡8）。
 *
 * @return 根路径且 [defaultShare] 为空时返回 null（调用方给引导文案）
 */
internal fun splitSmbPath(path: String, defaultShare: String?): Pair<String, String>? {
    val trimmed = path.trim('/')
    if (trimmed.isEmpty()) {
        val share = defaultShare ?: return null
        return share to ""
    }
    val parts = trimmed.split('/').filter { it.isNotEmpty() }
    val share = parts.first()
    val rest = parts.drop(1).joinToString("\\")
    return share to rest
}
