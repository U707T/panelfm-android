package com.u707t.panelfm.core.vfs.ftp

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.MimeTypes
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
import com.u707t.panelfm.core.vfs.partNameOf
import com.u707t.panelfm.core.vfs.ProgressCallback
import com.u707t.panelfm.core.vfs.Resumability
import com.u707t.panelfm.core.vfs.VfsCapabilities
import com.u707t.panelfm.core.vfs.VfsEnv
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsFactory
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsState
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VfsWriter
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.deleteTolerant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException

internal fun createFtpParentsChecked(
    path: String,
    createDirectory: (String) -> Boolean,
    isDirectory: (String) -> Boolean,
    fail: (String, Exception) -> Nothing,
) {
    var current = ""
    for (seg in path.trim('/').split('/').filter { it.isNotEmpty() }) {
        current = "$current/$seg"
        val createFailure = try {
            if (createDirectory(current)) null else IllegalStateException("FTP拒绝创建目录：$current")
        } catch (e: Exception) {
            e
        }
        val exists = try {
            isDirectory(current)
        } catch (e: Exception) {
            fail(current, e)
        }
        if (!exists) fail(current, createFailure ?: IllegalStateException("FTP未创建目录：$current"))
    }
}

internal const val FTPS_ENDPOINT_CHECKING_ENABLED = true

internal fun ftpsTrustManager(
    trustSelfSigned: Boolean,
    systemProvider: () -> javax.net.ssl.X509TrustManager,
): javax.net.ssl.X509TrustManager =
    if (trustSelfSigned) com.u707t.panelfm.core.vfs.TlsTrust.trustManager else systemProvider()

/**
 * FTP / FTPS 协议实现（commons-net）。
 *
 *  - 控制连接串行（[controlMutex]）：建连与全部命令共用同一把锁；锁等待超时给「忙」文案
 *  - MLSD 优先，失败回退 LIST（commons-net 自带解析器，覆盖 UNIX/IIS/NetWare）
 *  - 下载断点续传：REST + RETR（rangeRead = true）
 *  - 上传不做偏移续写（服务器行为不一致，避免写坏文件）；写侧先落 `.name.panelfm.part`，
 *    commit 时改名落位——覆盖上传失败不再触碰原文件
 *  - FTPS：显式 AUTH TLS / 隐式 990 + PBSZ 0 / PROT P
 */
class FtpVfs(
    private val cfg: FtpConfig,
    private val env: VfsEnv,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + env.dispatchers.vfs),
    private val clientFactory: (() -> FTPClient)? = null,
    private val systemTrustManagerProvider: (() -> javax.net.ssl.X509TrustManager)? = null,
    /** 控制连接锁的等待上限（默认 [CONTROL_WAIT_MS]；测试可缩短以验证「忙」文案）。 */
    private val controlWaitMs: Long = CONTROL_WAIT_MS,
) : VirtualFileSystem {

    override val id: String = "${if (cfg.tls) "ftps" else "ftp"}:${cfg.host}:${cfg.port}"
    override val scheme: String get() = if (cfg.tls) "ftps" else "ftp"
    override val label: String = "${cfg.host}:${cfg.port}"

    override val capabilities = VfsCapabilities(
        rename = true,
        serverSideCopy = false,
        rangeRead = true,          // 下载续传（REST）
        rangeWrite = false,
        resumable = Resumability.NONE,
        permissions = true,        // SITE CHMOD（部分服务器支持）
        // 特殊位：发 4 位八进制（SITE CHMOD 4755），服务器拒绝时明确报错，绝不静默截断成 755
        specialPermissions = true,
        space = false,
        symlinks = false,
        recursiveDelete = true,
        touch = true,
        setModified = true,        // MFMT（RFC 3659；服务器不支持时静默忽略）
        streamingList = true,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val controlMutex = Mutex()

    /**
     * 数据连接的 `SO_TIMEOUT`（毫秒）：`cfg.timeoutMs` 与 [MIN_DATA_IDLE_MS] 取大。
     *
     * 默认 20s 对慢链路 / 服务器缓冲太小（大文件在服务端 write 缓冲里排队时，客户端可能
     * 20s 收不到任何字节），而 [FtpReader] 不重试 → 慢速大文件会被误杀。SFTP 侧同样是 30s 下限。
     */
    internal val dataIdleMs: Long = cfg.timeoutMs.toLong().coerceAtLeast(MIN_DATA_IDLE_MS)
    private var client: FTPClient? = null

    // ------------------------------------------------------------------ 连接

    private fun defaultSystemTrustManager(): javax.net.ssl.X509TrustManager {
        val factory = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
        )
        factory.init(null as java.security.KeyStore?)
        return factory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("系统未提供 X509 信任管理器")
    }

    private fun newClient(): FTPClient {
        val c: FTPClient = clientFactory?.invoke() ?: when {
            cfg.implicitTls -> FTPSClient(true)
            cfg.tls -> FTPSClient(false)
            else -> FTPClient()
        }
        c.connectTimeout = cfg.timeoutMs
        c.defaultTimeout = cfg.timeoutMs
        // 数据连接（STOR / RETR / LIST 的 socket）默认**没有任何 SO_TIMEOUT**：一次卡死的上传
        // 会让数据连接永久挂住，控制锁再也不释放，整条会话永远显示「忙」。
        //
        // 下限 [MIN_DATA_IDLE_MS]：默认 20s 的 `cfg.timeoutMs` 对慢链路 / 服务器缓冲太小
        // （一个大文件在服务端 write 缓冲里排队时，客户端可能 20s 收不到任何字节），
        // 而 [FtpReader] 不重试 → 慢速大文件会被误杀。SFTP 侧同样是 30s 下限。
        // 注意 `SO_TIMEOUT` 只作用于**读**：上传时对端卡住（TCP 发送缓冲未满）仍由
        // 控制连接的 `defaultTimeout` 兜底，不会被这条读超时误伤。
        c.dataTimeout = java.time.Duration.ofMillis(dataIdleMs)
        // MT「编码」：文件名编码（非法名称回退 UTF-8，避免连不上；MT 文案「编码名称不存在」）
        c.controlEncoding = runCatching { java.nio.charset.Charset.forName(cfg.encoding).name() }
            .getOrElse { "UTF-8" }
        c.listHiddenFiles = true
        if (c is FTPSClient) {
            c.isEndpointCheckingEnabled = FTPS_ENDPOINT_CHECKING_ENABLED
            c.trustManager = ftpsTrustManager(
                cfg.trustSelfSigned,
                systemTrustManagerProvider ?: ::defaultSystemTrustManager,
            )
        }
        return c
    }

    /** 建立/复用连接（**调用方必须已持有 controlMutex**，否则会死锁） */
    private suspend fun ensureClientLocked(): FTPClient {
        client?.takeIf { it.isConnected }?.let { return it }
        var opened: FTPClient? = null
        try {
            val ready = withContext(env.dispatchers.vfs) {
                newConnectedClient().also { opened = it }
            }
            // 阻塞登录不响应协程取消；回到调用方且仍有效后才能发布连接。
            currentCoroutineContext().ensureActive()
            client = ready
            _state.value = VfsState.Ready
            return ready
        } catch (e: Exception) {
            // withContext 返回时也可能取消，已建好的连接仍由本次尝试负责关闭。
            withContext(NonCancellable + env.dispatchers.vfs) {
                runCatching { opened?.disconnect() }
            }
            throw e
        }
    }

    private fun newConnectedClient(): FTPClient {
        val c = newClient()
        try {
            c.connect(cfg.host, cfg.port)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) throw VfsException.Auth("FTP 服务拒绝连接（${c.replyCode}）")
            if (c is FTPSClient) { c.execPBSZ(0); c.execPROT("P") }
            if (!c.login(cfg.user, cfg.password ?: "")) throw VfsException.Auth("FTP 登录失败（${c.replyCode}）")
            if (!c.setFileType(FTP.BINARY_FILE_TYPE)) throw VfsException.ProtocolError("无法启用二进制传输")
            if (cfg.passive) { c.enterLocalPassiveMode(); c.setUseEPSVwithIPv4(true) }
            else c.enterLocalActiveMode()
            if (cfg.basePath.isNotBlank() && cfg.basePath != "/" && !c.changeWorkingDirectory(cfg.basePath)) {
                throw VfsException.Permission("无法进入 FTP 根路径")
            }
            return c
        } catch (e: Exception) {
            runCatching { c.disconnect() }
            if (e is CancellationException) throw e
            throw wrap(e)
        }
    }

    /** 下载 / 上传各自的**独立控制连接**（不参与控制锁，close() 统一清理）。 */
    private val readerClients = java.util.concurrent.ConcurrentHashMap.newKeySet<FTPClient>()

    private val writerClients = java.util.concurrent.ConcurrentHashMap.newKeySet<FTPClient>()

    /**
     * 正在上传的目标路径。
     *
     * 独立连接之后，「同一目标同时只有一个 writer」不再由控制锁兜住，改在这里显式占位：
     * 两个 writer 同时写同一个 `.panelfm.part` 会互相截断，最后谁 commit 谁赢（数据不可预期）。
     */
    private val activeUploads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun disconnect() {
        runCatching { client?.logout() }
        runCatching { client?.disconnect() }
        client = null
    }

    override suspend fun connect() {
        // 与命令入口同一口径：上传 / 播放正在独占控制连接时，浏览器刷新不能无限转圈等人
        // （旧实现用无上限的 `controlMutex.withLock`，锁一旦被长传输占住，「浏览」就一直挂着）。
        acquireControlLock()
        try {
            _state.value = VfsState.Connecting
            try {
                ensureClientLocked()
                // 复用已有连接也必须退出 Connecting。
                _state.value = VfsState.Ready
            } catch (e: CancellationException) {
                _state.value = if (client?.isConnected == true) VfsState.Ready else VfsState.Idle
                throw e
            } catch (e: Exception) {
                _state.value = VfsState.Error(e.message ?: "连接失败")
                throw e
            }
        } finally {
            controlMutex.unlock()
        }
    }

    /**
     * 获取控制锁；长时间拿不到（有传输 / 播放独占，或异常路径未释放）时报「忙」而不是无限挂起。
     * 锁的语义：整条 FTP 控制连接同一时刻只允许一个使用方（发命令 + 读回复）。
     */
    private suspend fun acquireControlLock() {
        withTimeoutOrNull(controlWaitMs) { controlMutex.lock() }
            ?: throw VfsException.ProtocolError("FTP 控制连接忙（可能正在传输或播放），请稍后重试")
    }

    /**
     * 命令入口：**在锁内**执行 block。旧实现只串行了建连、命令在锁外并发执行——
     * 同一条控制连接上两个命令交错会让回复错配（commons-net 的 FTPClient 非线程安全）。
     */
    private suspend fun <T> withControl(block: suspend (FTPClient) -> T): T {
        acquireControlLock()
        try {
            try {
                return block(ensureClientLocked())
            } catch (e: IOException) {
                disconnect()
                throw wrap(e)
            }
        } finally {
            controlMutex.unlock()
        }
    }

    private fun wrap(e: Exception): VfsException = when (e) {
        is VfsException -> e
        is UnknownHostException -> VfsException.Network(VfsException.Network.Kind.DNS, "域名解析失败：${cfg.host}", e)
        is SocketTimeoutException -> VfsException.Network(VfsException.Network.Kind.TIMEOUT, "FTP 超时：${cfg.host}:${cfg.port}", e)
        is IOException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
        else -> VfsException.ProtocolError(e.message ?: "FTP 错误", e)
    }

    // ------------------------------------------------------------------ 读流错误口径

    /**
     * 读流失败 → 会话 [VfsState.Error]（只对网络类失败；认证 / 配额等不动会话状态）。
     *
     * 与 WebDAV `DavReader` 的 `onNetworkFailure` 同一目的：用户在看播放器 / 预览时
     * 顶部状态不能还写着「就绪」，否则「下载失败」和「文件本来就没内容」分不开。
     */
    private fun publishStreamFailure(failure: VfsException) {
        if (failure !is VfsException.Network) return
        _state.value = VfsState.Error(
            failure.message?.takeIf { it.isNotBlank() } ?: failure.userMessage,
        )
    }

    /** 读到字节 → 从 Error 恢复 Ready（Idle / Connecting 保持不变）。 */
    private fun markStreamSuccess() {
        if (_state.value is VfsState.Error) _state.value = VfsState.Ready
    }

    // ------------------------------------------------------------------ 列表

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> = withControl { c ->
        withContext(env.dispatchers.vfs) {
            val path = uri.path
            val files: Array<FTPFile> = try {
                c.mlistDir(path) ?: c.listFiles(path)
            } catch (e: IOException) {
                c.listFiles(path)
            }
            // commons-net 的数据连接失败**不抛异常**，而是返回空数组 → 界面显示空目录，
            // 用户以为文件全没了。与 requireAbsent 同口径：确认这次的应答是完成态才算成功。
            if (!FTPReply.isPositiveCompletion(c.replyCode)) {
                throw wrap(IOException("列目录失败（${c.replyCode} ${c.replyString}）"))
            }
            val items = files
                .filter { it.name != "." && it.name != ".." }
                .filter { options.showHidden || !it.name.startsWith(".") }
                .filter { options.filter.isNullOrBlank() || it.name.contains(options.filter!!, ignoreCase = true) }
                .map { toMeta(uri, it) }
            sortFileItems(items, options.sort)
        }
    }

    override suspend fun stat(uri: VfsUri): FileMetadata = withControl { c ->
        withContext(env.dispatchers.vfs) {
            val parent = uri.parent
            if (parent == null) {
                return@withContext FileMetadata.dir(uri, uri.name.ifEmpty { "/" })
            }
            // 先试 MLST（一条命令，不用把整个父目录列一遍）；服务器不支持 / 目标不存在时回退旧逻辑
            val single = runCatching { c.mlistFile(uri.path) }.getOrNull()
                ?.takeIf { it.type != FTPFile.UNKNOWN_TYPE }
            if (single != null) {
                if (single.name.isNullOrEmpty()) single.name = uri.name
                return@withContext toMeta(parent, single)
            }
            val files = runCatching { c.mlistDir(parent.path) }.getOrNull()
                ?: c.listFiles(parent.path)
            val found = files.firstOrNull { it.name == uri.name }
                ?: run {
                    // 某些服务器 MLSD 不返回目录自身，做一次 CWD 探测
                    if (c.changeWorkingDirectory(uri.path)) {
                        c.changeWorkingDirectory(parent.path.ifEmpty { "/" })
                        return@withContext FileMetadata.dir(uri, uri.name)
                    }
                    throw VfsException.NotFound(uri)
                }
            toMeta(parent, found)
        }
    }

    private fun toMeta(parent: VfsUri, f: FTPFile): FileMetadata {
        val uri = parent.child(f.name)
        val isDir = f.isDirectory
        val perms = runCatching { ftpPermissions(f) }.getOrNull()
        val time = runCatching { f.timestampInstant.toEpochMilli() }.getOrElse { -1L }
        return FileMetadata(
            uri = uri,
            name = f.name,
            isDirectory = isDir,
            isSymlink = f.isSymbolicLink,
            symlinkTarget = f.link,
            size = if (isDir) -1L else f.size,
            lastModified = time,
            mimeType = if (isDir) null else MimeTypes.of(f.name.substringAfterLast('.', "")),
            permissions = perms,
            owner = f.user,
            group = f.group,
        )
    }

    private fun ftpPermissions(f: FTPFile): Int? {
        if (!f.hasPermission(FTPFile.USER_ACCESS, FTPFile.READ_PERMISSION) &&
            !f.hasPermission(FTPFile.USER_ACCESS, FTPFile.WRITE_PERMISSION)
        ) return null
        var mode = 0
        if (f.hasPermission(FTPFile.USER_ACCESS, FTPFile.READ_PERMISSION)) mode = mode or 0b100_000_000
        if (f.hasPermission(FTPFile.USER_ACCESS, FTPFile.WRITE_PERMISSION)) mode = mode or 0b010_000_000
        if (f.hasPermission(FTPFile.USER_ACCESS, FTPFile.EXECUTE_PERMISSION)) mode = mode or 0b001_000_000
        if (f.hasPermission(FTPFile.GROUP_ACCESS, FTPFile.READ_PERMISSION)) mode = mode or 0b000_100_000
        if (f.hasPermission(FTPFile.GROUP_ACCESS, FTPFile.WRITE_PERMISSION)) mode = mode or 0b000_010_000
        if (f.hasPermission(FTPFile.GROUP_ACCESS, FTPFile.EXECUTE_PERMISSION)) mode = mode or 0b000_001_000
        if (f.hasPermission(FTPFile.WORLD_ACCESS, FTPFile.READ_PERMISSION)) mode = mode or 0b000_000_100
        if (f.hasPermission(FTPFile.WORLD_ACCESS, FTPFile.WRITE_PERMISSION)) mode = mode or 0b000_000_010
        if (f.hasPermission(FTPFile.WORLD_ACCESS, FTPFile.EXECUTE_PERMISSION)) mode = mode or 0b000_000_001
        return mode
    }

    // ------------------------------------------------------------------ 写

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = withControl { c ->
        withContext(env.dispatchers.vfs) {
            if (parents) {
                mkdirParentsChecked(c, uri.path)
            } else if (!c.makeDirectory(uri.path)) {
                throw VfsException.Io("创建目录失败：${uri.path}")
            }
        }
    }

    private fun mkdirParentsChecked(c: FTPClient, path: String) {
        createFtpParentsChecked(
            path = path,
            createDirectory = c::makeDirectory,
            isDirectory = { ftpDirectoryExists(c, it) },
            fail = { current, e ->
                if (e is IllegalStateException) {
                    throw VfsException.Io("创建目录失败：$current", e)
                }
                throw wrap(e)
            },
        )
    }

    /** MLST when available; otherwise CWD + PWD verifies a directory without leaving the session there. */
    private fun ftpDirectoryExists(c: FTPClient, path: String): Boolean {
        val mlst = runCatching { c.mlistFile(path) }.getOrNull()
        if (mlst != null) return mlst.isDirectory

        val previous = c.printWorkingDirectory()
            ?: throw VfsException.Io("无法读取FTP当前目录，不能确认目标目录：$path")
        if (!c.changeWorkingDirectory(path)) return false
        if (!c.changeWorkingDirectory(previous)) {
            throw VfsException.Io("已检查目录但无法恢复FTP当前目录：$previous")
        }
        return true
    }

    override suspend fun touch(uri: VfsUri) = withControl { c ->
        withContext(env.dispatchers.vfs) {
            requireAbsent(c, uri)
            if (!c.storeFile(uri.path, ByteArray(0).inputStream())) {
                throw VfsException.Io("创建文件失败（${c.replyCode}）")
            }
            Unit
        }
    }

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = withControl { c ->
        withContext(env.dispatchers.vfs) {
            // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批。
            deleteTolerant(uris, onProgress) { deleteRecursive(c, it.path) }
        }
    }

    private suspend fun deleteRecursive(c: FTPClient, path: String) {
        val files = runCatching { c.mlistDir(path) }.getOrNull() ?: c.listFiles(path)
        for (f in files) {
            if (f.name == "." || f.name == "..") continue
            // 递归删除没有挂起点时，取消要等整棵树删完才生效。语义不变：中断即「剩下没删」。
            currentCoroutineContext().ensureActive()
            val childPath = path.trimEnd('/') + "/" + f.name
            if (f.isDirectory) deleteRecursive(c, childPath) else c.deleteFile(childPath)
        }
        currentCoroutineContext().ensureActive()
        if (!c.removeDirectory(path) && !c.deleteFile(path)) {
            throw VfsException.Permission("删除失败：$path")
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = withControl { c ->
        withContext(env.dispatchers.vfs) {
            to.parent?.let { parent -> mkdirBlocking(c, parent.path) }
            requireAbsent(c, to)
            val ok = c.rename(from.path, to.path)
            if (!ok) throw VfsException.ProtocolError("重命名失败（${c.replyCode} ${c.replyString}）")
            true
        }
    }

    // FTP has no portable exclusive STOR. Check a successful parent listing while holding the control lock.
    private fun requireAbsent(c: FTPClient, uri: VfsUri) {
        val parent = uri.parent ?: throw VfsException.Conflict(uri)
        val files = runCatching { c.mlistDir(parent.path) }.getOrNull() ?: c.listFiles(parent.path)
        if (!FTPReply.isPositiveCompletion(c.replyCode)) throw VfsException.Permission("无法确认目标是否存在")
        if (files.any { it.name == uri.name }) throw VfsException.Conflict(uri)
    }

    private fun mkdirBlocking(c: FTPClient, path: String) {
        if (path.isBlank() || path == "/") return
        mkdirParentsChecked(c, path)
    }

    override suspend fun setPermissions(uri: VfsUri, mode: Int) = withControl { c ->
        withContext(env.dispatchers.vfs) {
            // 12 位：旧实现 `mode and 0x1FF` 把 SUID/SGID/粘滞位抹掉，
            // 用户勾了 4755、服务器只收到 755，界面却照样报「权限已修改」。
            val special = mode and 0xF00 != 0
            val octal = Integer.toOctalString(mode and 0xFFF)
            c.sendCommand("SITE CHMOD", "$octal ${uri.path}")
            if (c.replyCode >= 400) {
                // 拒绝要如实说清是哪一档失败：只支持 9 位的服务器会在这里暴露出来，
                // 而不是让用户以为特殊位已经生效。
                throw VfsException.Unsupported(
                    if (special) {
                        "服务器拒绝设置特殊权限位（SITE CHMOD $octal 返回 ${c.replyCode}）；" +
                            "该服务器可能只支持 9 位权限。"
                    } else {
                        "服务器不支持 SITE CHMOD"
                    },
                )
            }
            Unit
        }
    }

    /**
     * MT「保留文件时间」：FTP 用 MFMT（RFC 3659）。
     * 服务器不认时返回 5xx，这里抛 Unsupported 由调用方静默忽略（不中断传输）。
     */
    override suspend fun setModified(uri: VfsUri, epochMillis: Long): Unit = withControl { c ->
        withContext(env.dispatchers.vfs) {
            val stamp = java.time.Instant.ofEpochMilli(epochMillis)
                .atZone(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
            c.sendCommand("MFMT", "$stamp ${uri.path}")
            if (c.replyCode >= 400) throw VfsException.Unsupported("服务器不支持 MFMT")
        }
    }

    // ------------------------------------------------------------------ 流

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
        FtpReader(uri, offset)

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
        if (offset > 0L) throw VfsException.Unsupported("FTP 上传断点续传不稳定，已改为整文件重传")
        return FtpWriter(uri)
    }

    override fun close() {
        readerClients.toList().forEach { runCatching { it.disconnect() } }
        readerClients.clear()
        writerClients.toList().forEach { runCatching { it.disconnect() } }
        writerClients.clear()
        activeUploads.clear()
        disconnect()
        _state.value = VfsState.Idle
    }

    companion object {
        private const val SEQUENTIAL_SNIFF = 64 * 1024

        /** 控制锁最长等待：超时报「忙」（旧实现无限挂起） */
        private const val CONTROL_WAIT_MS = 30_000L

        /** 数据连接读超时下限（与 SFTP 的 `MIN_DATA_IDLE_MS` 同口径：慢链路不要误杀）。 */
        private const val MIN_DATA_IDLE_MS = 30_000L
    }

    /** Downloads own a separate FTP connection; uploads and metadata retain their shared control lock. */
    private inner class FtpReader(private val uri: VfsUri, private val startOffset: Long) : VfsReader {

        @Volatile private var closed = false
        @Volatile private var dataClient: FTPClient? = null
        private var stream: InputStream? = null
        private var pos = startOffset
        private var bytesRead = 0L

        override var size: Long? = null
            private set

        override val supportsSeek: Boolean get() = false
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            if (position != startOffset) throw VfsException.Unsupported("FTP 流不支持任意 seek")
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = try {
                ensureOpen()
                stream!!.read(buffer, offset, length)
            } catch (e: Exception) {
                // 读流断了：原始 IOException 不能直接抛给 UI（会显示「Broken pipe」这种英文
                // socket 文案，且会话状态还是「就绪」）。归一 + 置 Error，见 ftpReadFailure。
                throw readFailure(e)
            }
            if (n > 0) {
                pos += n
                bytesRead += n
                markStreamSuccess()
            }
            return n
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray = withContext(env.dispatchers.vfs) {
            // 顺序流协议：只支持「从文件头开始、流尚未被消费」的预读（探测场景）。
            // 其它组合一律拒绝——继续读会把位置带偏（与顺序 read 混用会读到错误位置）；
            // 旧实现对此零校验，且读完不推进 pos。
            if (position != 0L || startOffset != 0L || bytesRead != 0L || length > FtpVfs.SEQUENTIAL_SNIFF) {
                throw VfsException.Unsupported("FTP 顺序流仅支持从 0 起的首次预读")
            }
            val local = ByteArray(length)
            var read = 0
            try {
                ensureOpen()
                while (read < length) {
                    val n = stream!!.read(local, read, length - read)
                    if (n < 0) break
                    read += n
                }
            } catch (e: Exception) {
                throw readFailure(e)
            }
            // 数据确实被流消费：同步推进位置，保持 position 诚实
            if (read > 0) {
                pos += read
                bytesRead += read
                markStreamSuccess()
            }
            if (read == length) local else local.copyOf(read)
        }

        /** 读流异常归一 + 同步会话状态（认证 / 配额等已有语义原样保留）。 */
        private fun readFailure(e: Exception): VfsException =
            ftpReadFailure(e).also { publishStreamFailure(it) }

        private suspend fun ensureOpen() {
            if (closed) throw IOException("FTP reader closed")
            if (stream != null) return
            withContext(env.dispatchers.vfs) {
                val c = newConnectedClient()
                dataClient = c
                readerClients.add(c)
                try {
                    if (closed) throw IOException("FTP reader closed")
                    val total = runCatching { c.mlistFile(uri.path)?.size }.getOrNull()
                        ?: runCatching { c.size(uri.path).toLong() }.getOrDefault(-1L)
                    size = total.takeIf { it >= 0 }
                    if (startOffset > 0) c.setRestartOffset(startOffset)
                    stream = c.retrieveFileStream(uri.path)
                        ?: throw VfsException.ProtocolError("无法开始下载：${c.replyCode}")
                    if (closed) throw IOException("FTP reader closed")
                } catch (e: Exception) {
                    close()
                    throw wrap(e)
                }
            }
        }

        override fun close() {
            closed = true
            val c = dataClient
            dataClient = null
            runCatching { stream?.close() }
            stream = null
            if (c != null) {
                runCatching { c.completePendingCommand() }
                runCatching { c.disconnect() }
                readerClients.remove(c)
            }
        }
    }

    /**
     * 上传：先写同目录 `.name.panelfm.part`，commit 时服务端改名落位（与 SFTP / SMB 同款）——
     * 上传失败 / 取消不再触碰目标文件（旧实现直写目标，中断即毁原文件）。
     */
    private inner class FtpWriter(private val uri: VfsUri) : VfsWriter {

        private val partUri: VfsUri = uri.parent?.child(partNameOf(uri.name)) ?: uri

        /**
         * 上传自己的一条控制连接（与 [FtpReader] 同款，审计 🟡）。
         *
         * 旧实现从第一块数据起就 `acquireControlLock()` 并一直占到 commit/abort/close：
         * 期间同会话的 list / stat / rename / delete 全部等锁，30s 后报「忙」——
         * 一个大文件上传就让整个 FTP 会话不可用。数据面本来就该有自己的控制连接。
         */
        private var dataClient: FTPClient? = null
        private var stream: OutputStream? = null
        private var written = 0L
        private var finished = false

        override val writtenBytes: Long get() = written
        override val resumable: Resumability get() = Resumability.NONE

        private suspend fun ensureOpen() {
            if (stream != null) return
            withContext(env.dispatchers.vfs) {
                val c = try {
                    newConnectedClient()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e                                  // 取消原样透传，不能折成协议错误
                } catch (e: Exception) {
                    throw wrap(e)
                }
                // 同一目标已有上传在进行：拒绝（独立连接后不再有控制锁兜底）
                if (!activeUploads.add(uri.path)) {
                    runCatching { c.disconnect() }
                    throw VfsException.Io("该文件已有上传在进行，请等待完成：${uri.displayPath}")
                }
                dataClient = c
                writerClients.add(c)
                try {
                    uri.parent?.let { mkdirBlocking(c, it.path) }
                    val s = c.storeFileStream(partUri.path)
                        ?: throw VfsException.ProtocolError("无法开始上传：${c.replyCode} ${c.replyString}")
                    stream = s
                } catch (e: kotlinx.coroutines.CancellationException) {
                    releaseClient()
                    throw e
                } catch (e: Exception) {
                    releaseClient()
                    throw wrap(e)
                }
            }
        }

        /**
         * 关掉上传自己的控制连接并注销登记（commit / abort / close 三处共用）。
         *
         * **只清自己占的位**（审计 P0）：`dataClient` 是「本次上传真的拿到连接并成功占位」的标志。
         * 占位失败的那个 writer 走 abort/close 时 `dataClient` 为 null，必须**什么都不做** ——
         * 否则它会把**别人**的 `activeUploads` 条目删掉，第三个 writer 就能并发写同一目标。
         */
        private fun releaseClient() {
            val c = dataClient ?: return
            dataClient = null
            activeUploads.remove(uri.path)
            runCatching { c.disconnect() }
            writerClients.remove(c)
        }

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            try {
                ensureOpen()
                stream!!.write(buffer, offset, length)
            } catch (e: Exception) {
                // 裸调用时断链的英文 socket 原文会直出 UI，且会话状态仍写着「就绪」
                throw ftpWriteFailure(e).also { publishStreamFailure(it) }
            }
            written += length
            markStreamSuccess()
        }

        override suspend fun flush() {
            runCatching { stream?.flush() }
        }

        override suspend fun commit() {
            if (finished) return
            finished = true
            // 0 字节文件（touch）可能从未 write：补一次 ensureOpen，保证 part 真实存在后再改名
            if (stream == null) ensureOpen()
            runCatching { stream?.close() }
            stream = null
            val c = dataClient
            if (c == null) {
                releaseClient()
                throw VfsException.ProtocolError("上传未完成：控制连接已丢失")
            }
            if (!c.completePendingCommand()) {
                // 数据连接未正常结束：part 作废，目标文件自始至终未被触碰
                runCatching { c.deleteFile(partUri.path) }
                releaseClient()
                throw VfsException.ProtocolError("上传未完成（${c.replyCode} ${c.replyString}）")
            }
            // part → 正式名。个别服务器对已存在的目标拒绝 RNTO：报错并保持原文件不动
            //（不做「先删旧再重试」——那会给「新旧都没了」留窗口）。半成品由 abort 清理。
            val renamed = c.rename(partUri.path, uri.path)
            if (!renamed) {
                releaseClient()
                throw VfsException.ProtocolError("保存失败：服务器拒绝改名（${c.replyCode} ${c.replyString}）")
            }
            releaseClient()
            Logx.d("FtpVfs", "uploaded ${uri.path} ($written bytes)")
        }

        override suspend fun abort() {
            // 只清 part；目标文件不再被本实现触碰（旧实现 deleteFile(uri.path)，会把原文件连同半成品一起删）
            finished = true
            runCatching { stream?.close() }
            stream = null
            dataClient?.let { c ->
                runCatching { c.abort() }
                runCatching { c.completePendingCommand() }
                runCatching { c.deleteFile(partUri.path) }
            }
            releaseClient()
        }

        /**
         * 非正常结束（失败 / 取消）时兜底：关流、终止挂起命令、**关掉上传自己的控制连接**。
         * 旧实现是空实现——传输失败时数据连接与控制连接都留在那里，整个 FTP 会话死锁。
         * 半成品 part 由 [abort] 清理（引擎的各失败路径统一走 abort）。
         */
        override fun close() {
            if (stream == null && dataClient == null) return
            runCatching { stream?.close() }
            stream = null
            dataClient?.let { c ->
                runCatching { c.abort() }
                runCatching { c.completePendingCommand() }
            }
            releaseClient()
        }
    }
}

/** 自签证书：仅用于用户显式勾选「信任自签」的 FTPS 连接。 */
class FtpVfsFactory(private val schemeName: String = "ftp") : VfsFactory {
    override val scheme: String get() = schemeName

    override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
        FtpVfs(FtpConfig.from(config, secret, env.trustSelfSignedDefault()), env)
}

/**
 * 读流异常 → 统一口径（与 WebDAV `DavReader` 一致；S3 / SFTP / SMB / FTP 各有一份，改动请同步）。
 *
 * 为什么必须归一：`TransferTask` 用 `(e as? VfsException)?.userMessage ?: e.message` 生成失败原因，
 * 旧实现直接把 `stream.read()` 的原始 IOException 抛出去 —— 用户看到的是
 * 「Broken pipe」「unexpected end of stream」这类英文 socket 文案，没有「可重试」的提示，
 * 顶部会话状态也还写着「就绪」，预览 / 播放只能把它当普通失败。
 *
 * 规则：
 *  - 取消（`CancellationException`）原样透传：那是用户自己停的，不是可重试的失败；
 *  - 已经是 [VfsException]（认证 / 配额 / 不存在 / 协议错误）原样返回，**绝不**归成网络错误；
 *  - 超时 → [VfsException.Network.Kind.TIMEOUT]，其余 IO → UNREACHABLE，文案「读取中断：…，可重试」；
 *  - 非 IO 的意外异常 → 协议错误（不冒充网络问题）。
 *
 * 纯函数，无 Android 依赖 —— 可纯 JVM 单测（见 `FtpReaderFailureTest`）。
 */
internal fun ftpReadFailure(e: Exception): VfsException = ftpStreamFailure(e, "读取中断")

/**
 * 写流异常 → 同一套口径（文案前缀换成「写入中断」；审计 🟡4）。
 *
 * 旧实现 `stream.write(...)` 裸调用：断链时英文 socket 原文直出 UI，会话状态还写着「就绪」。
 */
internal fun ftpWriteFailure(e: Exception): VfsException = ftpStreamFailure(e, "写入中断")

/** 读 / 写流异常的公共实现：取消透传、已有语义保留、超时归 TIMEOUT、其它 IO 归 UNREACHABLE。 */
private fun ftpStreamFailure(e: Exception, action: String): VfsException {
    if (e is kotlinx.coroutines.CancellationException) throw e
    if (e is VfsException) return e
    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    if (e is SocketTimeoutException || detail.contains("timed out", ignoreCase = true)) {
        return VfsException.Network(VfsException.Network.Kind.TIMEOUT, "$action：$detail，可重试", e)
    }
    if (e is IOException) {
        return VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$action：$detail，可重试", e)
    }
    return VfsException.ProtocolError("$action：$detail", e)
}
