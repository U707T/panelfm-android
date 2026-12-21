package com.u707t.panelfm.core.vfs.webdav

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.model.ConnectionConfig
import com.u707t.panelfm.core.vfs.sortFileItems
import com.u707t.panelfm.core.vfs.FileMetadata
import com.u707t.panelfm.core.vfs.ListOptions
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * WebDAV 协议实现（自研客户端，OkHttp）。
 *
 *  - PROPFIND Depth 0/1 列目录与 stat
 *  - MOVE / COPY 走服务端快路径（零中转）
 *  - GET + Range 支持断点续传下载与流媒体
 *  - PUT 走管道流式上传（内存友好），落 `.part` 文件后 MOVE 合并（可配置）
 */
class WebDavVfs(
    private val cfg: DavConfig,
    private val env: VfsEnv,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + env.dispatchers.vfs),
) : VirtualFileSystem {

    override val id: String = "dav:${cfg.host}:${cfg.port}${cfg.basePath}"
    override val scheme: String = "dav"
    override val label: String = "${cfg.host}:${cfg.port}"

    override val capabilities = VfsCapabilities(
        rename = true,
        serverSideCopy = true,
        rangeRead = true,
        rangeWrite = false,           // 分片续传留待 M2 增强（当前为整体 PUT）
        resumable = Resumability.NONE,
        permissions = false,
        space = false,
        symlinks = false,
        recursiveDelete = true,
        touch = true,
        streamingList = false,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val http: OkHttpClient by lazy { DavHttp.client(cfg) }

    /** 串行化首次探测：双窗格 / 多个入口同时 connect 时只发一次 PROPFIND。 */
    private val connectMutex = Mutex()

    /**
     * 幂等懒连接。
     *
     * 浏览器每次导航 / 刷新都会调用 [connect]（见 `BrowserController.load`），旧实现每次都
     * 发一次 PROPFIND —— 刷新慢、且网络抖动时容易连环超时。现在：
     *  - 已是 [VfsState.Ready]：立即返回，**不发任何请求**；
     *  - 否则串行探测一次：成功置 Ready，失败清掉连接池里的空闲连接（可能已被服务器 /
     *    断网弄坏）并置 [VfsState.Error]，让下一次刷新重新探测；
     *  - [close] 后回到 Idle，下次 `connect()` 会重新真正探测。
     */
    override suspend fun connect() {
        if (_state.value is VfsState.Ready) return
        connectMutex.withLock {
            if (_state.value is VfsState.Ready) return@withLock
            _state.value = VfsState.Connecting
            try {
                retryingRead { probeRoot() }
                _state.value = VfsState.Ready
            } catch (e: kotlinx.coroutines.CancellationException) {
                _state.value = VfsState.Idle
                throw e
            } catch (e: Exception) {
                // 断网 / 服务器重启后，连接池里的空闲连接多半已经不可用：清掉，下次重建。
                runCatching { http.connectionPool.evictAll() }
                _state.value = VfsState.Error((e as? VfsException)?.userMessage ?: (e.message ?: "连接失败"))
                throw wrap(e)
            }
        }
    }

    /**
     * 连接探测：只发 PROPFIND `Depth: 0` 看 HTTP 状态，不解析 multistatus。
     *
     * connect 只需要确认「地址通 + 认证过」；把 XML 解析留给 list / stat 有两个好处：
     * 探测更快、失败原因更单纯（解析层的问题不会被误报成「连不上」）。
     */
    private suspend fun probeRoot() {
        val root = VfsUri.of(scheme, "${cfg.host}:${cfg.port}", "/")
        val url = DavHttp.url(cfg, "/")
        execute(
            Request.Builder().url(url)
                .method("PROPFIND", BODY_PROPFIND.toRequestBody(XML))
                .header("Depth", "0")
                .build()
        ).use { r ->
            when {
                r.code == 404 -> throw VfsException.NotFound(root)
                r.code == 401 || r.code == 403 -> throw VfsException.Auth("认证失败或被拒绝（${r.code}）", r.code)
                !r.isSuccessful -> throw httpError(r, root)
                else -> Unit
            }
        }
    }

    // ------------------------------------------------------------------ 列表 / 元数据

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> =
        withContext(env.dispatchers.vfs) {
            val items = propfind(uri, depth = 1)
                .filter { options.showHidden || !it.name.startsWith(".") }
                .filter { options.filter.isNullOrBlank() || it.name.contains(options.filter!!, ignoreCase = true) }
            sortFileItems(items, options.sort)
        }

    override suspend fun stat(uri: VfsUri): FileMetadata = withContext(env.dispatchers.vfs) {
        // 只读请求：断链 / 超时自动重试（响应体解析也在重试范围内）。
        retryingRead {
            val url = DavHttp.url(cfg, uri.path)
            val resp = execute(
                Request.Builder().url(url)
                    .method("PROPFIND", BODY_PROPFIND.toRequestBody(XML))
                    .header("Depth", "0")
                    .build()
            )
            resp.use { r ->
                if (r.code == 404) throw VfsException.NotFound(uri)
                if (!r.isSuccessful) throw httpError(r, uri)
                // stat：保留「自身」节点（skipSelf = false），才能拿到文件的类型与大小
                val parsed = DavXml.parseMultiStatus(
                    DavXml.newParser().apply { setInput(r.body.byteStream(), null) },
                    uri,
                    cfg.basePath,
                    skipSelf = false,
                )
                val self = parsed.firstOrNull() ?: FileMetadata(
                    uri = uri, name = uri.name.ifEmpty { "/" }, isDirectory = true,
                )
                if (self.uri.path == uri.path) self else self.copy(uri = uri.copy(path = self.uri.path), name = self.name)
            }
        }
    }

    override suspend fun exists(uri: VfsUri): Boolean =
        runCatching { stat(uri) }.isSuccess

    private suspend fun propfind(uri: VfsUri, depth: Int): List<FileMetadata> = retryingRead {
        val url = DavHttp.url(cfg, uri.path)
        val resp = execute(
            Request.Builder().url(url)
                .method("PROPFIND", BODY_PROPFIND.toRequestBody(XML))
                .header("Depth", depth.toString())
                .build()
        )
        resp.use { r ->
            when {
                r.code == 404 -> throw VfsException.NotFound(uri)
                r.code == 401 || r.code == 403 -> throw VfsException.Auth("认证失败或被拒绝（${r.code}）", r.code)
                !r.isSuccessful -> throw httpError(r, uri)
                else -> {
                    val parser = DavXml.newParser().apply { setInput(r.body.byteStream(), null) }
                    val list = DavXml.parseMultiStatus(parser, uri, cfg.basePath)
                    list.map { it.copy(uri = ensureAuthority(it.uri, uri)) }
                }
            }
        }
    }

    private fun ensureAuthority(child: VfsUri, parent: VfsUri): VfsUri =
        child.copy(scheme = parent.scheme, authority = parent.authority, query = parent.query)

    // ------------------------------------------------------------------ 写操作

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) = withContext(env.dispatchers.vfs) {
        if (uri.isRoot) return@withContext
        val segments = uri.path.trim('/').split('/').filter { it.isNotEmpty() }
        var current = uri.copy(path = "/")   // 保留 query（?c=），否则中途 stat 会丢会话
        for ((i, seg) in segments.withIndex()) {
            current = current.child(seg)
            if (!parents && i != segments.lastIndex) continue
            val existing = runCatching { stat(current) }.getOrNull()
            if (existing != null) continue
            val url = DavHttp.url(cfg, current.path)
            execute(Request.Builder().url(url).method("MKCOL", null).build()).use { r ->
                if (!r.isSuccessful && r.code != 405) throw httpError(r, current)
            }
        }
    }

    override suspend fun touch(uri: VfsUri) = withContext(env.dispatchers.vfs) {
        val url = DavHttp.url(cfg, uri.path)
        execute(Request.Builder().url(url).header("If-None-Match", "*")
            .put(ByteArray(0).toRequestBody("application/octet-stream".toMediaType())).build()).use { r ->
            if (r.code == 412) throw VfsException.Conflict(uri)
            if (!r.isSuccessful) throw httpError(r, uri)
        }
    }

    /**
     * 删除。
     *
     * **不给 DELETE 带 `Depth: infinity`**：RFC 4918 没有为 DELETE 定义 Depth 语义，
     * nginx-dav / lighttpd 等实现收到就直接 400 —— 表现为「删文件夹必失败」。
     * 目录改为「先递归删子项，再删目录自身」，每个请求都只带 path、语义由客户端保证。
     */
    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) = withContext(env.dispatchers.vfs) {
        // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批，收尾统一汇报部分成功。
        deleteTolerant(uris, onProgress) { deleteRecursive(it) }
    }

    /**
     * 递归删除：目录先删子项。`stat` / `list` 失败时按「不是目录」处理 ——
     * 直接让 DELETE 去报真正的错（404 / 403），不要在这里把原因吃掉。
     */
    private suspend fun deleteRecursive(uri: VfsUri) {
        val isDir = runCatching { stat(uri).isDirectory }.getOrDefault(false)
        if (isDir) {
            runCatching { list(uri) }.getOrDefault(emptyList()).forEach { child ->
                deleteRecursive(child.uri)
            }
        }
        val url = DavHttp.url(cfg, uri.path)
        execute(Request.Builder().url(url).delete().build()).use { r ->
            if (!r.isSuccessful && r.code != 404) throw httpError(r, uri)
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean = withContext(env.dispatchers.vfs) {
        val src = DavHttp.url(cfg, from.path)
        val dst = DavHttp.url(cfg, to.path)
        execute(
            Request.Builder().url(src).method("MOVE", null)
                .header("Destination", dst.toString())
                .header("Overwrite", "F")
                .build()
        ).use { r ->
            when {
                r.isSuccessful -> true
                r.code == 412 -> throw VfsException.Conflict(to)
                // 409 在这里**故意**保持「返回 false」而不是抛 Conflict：`rename` 的 false
                // 是「本后端不能服务端改名」的信号，调用方（`writeFileAtomically` /
                // 传输引擎）据此退回流式复制；改成异常会把「目标集合缺失」这类可恢复情况
                // 直接升级成失败。落位段（`publishFailure`）的 409 才是协议错误 ——
                // 那里临时件已经上传完，退回复制没有意义。
                r.code == 409 -> false
                else -> throw httpError(r, from)
            }
        }
    }

    override suspend fun serverSideCopy(from: VfsUri, to: VfsUri): Boolean = withContext(env.dispatchers.vfs) {
        val src = DavHttp.url(cfg, from.path)
        val dst = DavHttp.url(cfg, to.path)
        execute(
            Request.Builder().url(src).method("COPY", null)
                .header("Destination", dst.toString())
                .header("Overwrite", "T")
                .build()
        ).use { r -> r.isSuccessful }
    }

    // ------------------------------------------------------------------ 流

    /**
     * 服务器接受哪种临时名（v2.7.5）。
     *
     * 探测方式：往目标目录 PUT 一个 0 字节探测文件，2xx 就算接受，随即删掉。
     * 使用随机名与 If-None-Match:* 条件 PUT，避免探测覆盖目录中已有资源。
     * 405 / 501 仅表示该临时名不接受，降级到另一命名档；403 与 412 单独处理。
     * 网络、认证及其他不确定响应一律 fail closed，不推断模式、不触碰候选资源。
     *
     * 结果按目录缓存；缓存带时间戳，Direct 档会过期重探（v2.7.6，审计 🔵1），
     * 真实上传被 HTTP 拒绝时也会失效 —— 避免一次误判永久退化到 Direct。
     */
    private data class UploadModeCache(
        val mode: UploadMode,
        val probedAt: Long,
        /** 探测时遇到过 403：更像权限 / 只读，可能是临时策略，用更短 TTL 重探。 */
        val permissionDenied: Boolean,
    )

    private val uploadModes = java.util.concurrent.ConcurrentHashMap<String, UploadModeCache>()

    private suspend fun uploadModeFor(dir: String): UploadMode {
        val cached = uploadModes[dir]
        if (cached != null && !shouldReprobeUploadMode(
                cached.mode,
                cached.probedAt,
                System.currentTimeMillis(),
                cached.permissionDenied,
            )
        ) {
            return cached.mode
        }
        val probe = probeUploadMode(dir)
        uploadModes[dir] = UploadModeCache(probe.mode, System.currentTimeMillis(), probe.permissionDenied)
        return probe.mode
    }

    private data class ProbeOutcome(val mode: UploadMode, val permissionDenied: Boolean)

    private suspend fun probeUploadMode(dir: String): ProbeOutcome {
        val base = if (dir.endsWith("/")) dir else "$dir/"
        var permissionDenied = false
        var lastNameRejected = false
        for (mode in listOf(UploadMode.DotPart, UploadMode.PlainPart)) {
            when (probeTempName(base, mode)) {
                ProbeResult.Accepted -> return ProbeOutcome(mode, permissionDenied)
                // 403 与 405/501 分开记：403 更像权限 / 只读，更可能被修复 → 更短 TTL
                ProbeResult.PermissionDenied -> permissionDenied = true
                ProbeResult.NameRejected -> lastNameRejected = true
                // 条件 PUT 报 412 表示候选名已存在/条件不支持；不能误判为模式不支持。
                // 有限次换随机名后仍冲突则停止本次上传探测，不降级到可能危险的策略。
                ProbeResult.NameCollision -> throw VfsException.ProtocolError(
                    "WebDAV 上传探测名称冲突过多，已停止以保护目录中的现有文件；请重试。",
                )
            }
        }
        if (lastNameRejected && !permissionDenied) {
            throw VfsException.Unsupported(
                "该 WebDAV 服务器拒绝安全临时文件名，无法保证上传失败时保留旧文件。请改用支持临时文件的目录/服务器。",
            )
        }
        throw VfsException.ProtocolError(
            "无法安全确认 WebDAV 临时文件名；为保护目录现有文件已停止上传。",
        )
    }

    private enum class ProbeResult { Accepted, NameRejected, PermissionDenied, NameCollision }

    /**
     * 随机候选名 + If-None-Match 防覆盖。仅删除本次成功创建的唯一随机路径；412 绝不删除。
     * 如果 PUT 结果不确定（网络中断），保留随机候选而不是冒险 DELETE 可能被他人占用的路径。
     */
    private suspend fun probeTempName(base: String, mode: UploadMode): ProbeResult {
        repeat(3) {
            val path = base + probeNameFor(mode, java.util.UUID.randomUUID().toString().replace("-", ""))
            val url = DavHttp.url(cfg, path)
            var createdEtag: String? = null
            val result = try {
                execute(
                    Request.Builder().url(url)
                        .header("If-None-Match", "*")
                        .put(ByteArray(0).toRequestBody("application/octet-stream".toMediaType()))
                        .build(),
                ).use { r ->
                    when {
                        r.code == 412 || r.code == 428 -> ProbeResult.NameCollision
                        r.code == 403 -> ProbeResult.PermissionDenied
                        r.code == 405 || r.code == 501 -> ProbeResult.NameRejected
                        r.isSuccessful -> {
                            createdEtag = r.header("ETag")
                            ProbeResult.Accepted
                        }
                        else -> throw VfsException.ProtocolError(
                            "无法安全确认 WebDAV 临时文件名（HTTP ${r.code}）；为避免覆盖目录现有文件，已停止上传探测。",
                        )
                    }
                }
            } catch (e: VfsException) {
                throw e
            } catch (e: Exception) {
                Logx.w("WebDavVfs", "temp-name probe failed (${e.message}); stopping safely")
                // 结果不确定时不清理候选路径，也不假定可用；否则可能把后续数据写到不安全路径。
                throw VfsException.ProtocolError(
                    "无法安全确认 WebDAV 临时文件名（${e.message ?: "网络错误"}）；为保护目录现有文件已停止上传。",
                    e,
                )
            }
            when (result) {
                ProbeResult.NameCollision -> Unit // 换新随机路径重试；绝不 DELETE
                ProbeResult.Accepted -> {
                    // If server returns an entity tag, protect cleanup from deleting a resource
                    // that replaced our probe between PUT and DELETE. Without ETag, unique nonce
                    // remains the only ownership signal; do not claim cross-server atomic safety.
                    val cleanup = Request.Builder().url(url)
                    createdEtag?.let { cleanup.header("If-Match", it) }
                    runCatching { execute(cleanup.delete().build()).close() }
                    return result
                }
                else -> return result
            }
        }
        return ProbeResult.NameCollision
    }

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader =
        DavReader(
            http = http,
            url = DavHttp.url(cfg, uri.path),
            env = env,
            uri = uri,
            start = offset,
            onNetworkFailure = ::publishNetworkFailure,
            onNetworkSuccess = ::markNetworkSuccess,
        )

    /**
     * 目标是否存在（Direct 档覆盖保护用，v2.7.6）。
     *
     * @return true = 存在，false = 404（可以安全新建），null = 探测失败/无法确认。
     * 无法确认时按「可能存在」处理 —— 宁可拒绝上传，也不拿原文件做赌注。
     */
    private suspend fun probeTargetExists(uri: VfsUri): Boolean? = try {
        stat(uri)
        true
    } catch (e: VfsException.NotFound) {
        false
    } catch (e: Exception) {
        Logx.w("WebDavVfs", "Direct 上传前无法确认 ${uri.path} 是否存在：${e.message}；按存在处理")
        null
    }

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
        if (offset > 0L) throw VfsException.Unsupported("WebDAV 当前版本不支持按偏移续传上传")
        // 先用随机名 + If-None-Match:* 验证临时名可用；不确定时 fail closed。
        // 部分服务器（含某些反向代理 / 只放行白名单方法的网关）对**点开头文件**的 PUT 直接回
        // 405 Method Not Allowed —— 表现为「上传同名文件 100% 失败，选覆盖也没用」。
        // 按 点开头 → 不带点 → 直接写正式名 逐级降级，尽量保住原子替换。
        val mode = uploadModeFor(dirOfPath(uri.path))
        if (mode != UploadMode.DotPart) Logx.i("WebDavVfs", "upload mode for ${dirOfPath(uri.path)} = $mode")
        // Direct 档的 PUT 直接落正式名：覆盖已有文件时中途失败/取消会把原文件截断。
        // 目标已存在（或无法确认）时拒绝，把「不可恢复的数据损失」降级成「可操作的报错」。
        val targetExists = if (mode == UploadMode.Direct) probeTargetExists(uri) else false
        when (directWritePolicy(mode, targetExists)) {
            DirectWritePolicy.Atomic,
            DirectWritePolicy.DirectNewFile -> Unit
            DirectWritePolicy.RefuseExisting -> throw VfsException.Unsupported(
                "无法安全覆盖已有文件「${uri.name}」：该服务器不接受临时文件名，直接写入时" +
                    "中途失败会截断原文件。请先删除或重命名目标文件，或改用支持临时文件的服务器/目录。",
            )
            DirectWritePolicy.RefuseUnknown -> throw VfsException.ProtocolError(
                "无法确认目标文件是否已存在（${dirOfPath(uri.path)}）：该服务器只接受直接写入，" +
                    "为避免中途失败截断原文件已拒绝本次上传。请检查网络后重试。",
            )
        }
        return DavWriter(
            http = http,
            partUrl = DavHttp.url(cfg, partPathOf(uri.path, mode)),
            finalUrl = DavHttp.url(cfg, uri.path),
            targetPath = uri.path,
            mode = mode,
            scope = scope,
            dispatcher = env.dispatchers.vfs,
            expectedSize = size,
            // Direct 档新建文件：失败时删掉半成品（路径本来是空的，删了不会丢用户数据）
            cleanUpFinalOnFailure = mode == UploadMode.Direct && targetExists == false,
            executeRequest = ::execute,
            // 真实上传被 HTTP 拒绝 → 清掉该目录的探测缓存，下次重新探测（v2.7.6，审计 🔵1）
            onUploadRejected = { uploadModes.remove(dirOfPath(uri.path)) },
            // 上传中途断网 → 会话状态置 Error；上传成功 → 恢复 Ready（与只读请求同一口径）
            onNetworkFailure = ::publishNetworkFailure,
            onNetworkSuccess = ::markNetworkSuccess,
        )
    }

    override fun close() {
        // 只释放连接，不销毁 dispatcher：会话被空闲回收后仍可复用（下次调用自动重连）
        _state.value = VfsState.Idle
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.connectionPool.evictAll() }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 只读请求（PROPFIND / GET / HEAD / OPTIONS）的自动重试。
     *
     * 只在**可重试的传输层故障**上重试（见 [DavReconnect.isRetryableIo]）：超时、连接被
     * 重置 / 中断、对端提前关流。认证失败、404 / 409 / 507、协议错误、DNS 失败一律立即
     * 抛出 —— 重试只会把「明确的原因」拖成「白等 700ms，还是同一个错」。
     *
     * 每次重试都重新发起调用：OkHttp 在旧连接失败后会新建连接，所以**不清空连接池**，
     * 避免误伤正在进行的其它传输 / 播放。
     */
    private suspend fun <T> retryingRead(read: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                val result = read()
                markNetworkSuccess()
                return result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (attempt >= DavReconnect.MAX_ATTEMPTS || !isRetryableReadFailure(e)) {
                    throw finalReadFailure(e, attempt)
                }
                Logx.w(
                    "WebDavVfs",
                    "只读请求第 $attempt 次失败，${DavReconnect.retryDelayMs(attempt)}ms 后重试：${e.message}",
                )
                delay(DavReconnect.retryDelayMs(attempt))
                attempt++
            }
        }
    }

    /** 只有「可重试 IO」才重试；HTTP 状态映射出的 VfsException（认证 / 不存在 / 冲突…）一律不重试。 */
    private fun isRetryableReadFailure(e: Exception): Boolean = when (e) {
        is VfsException.Network -> DavReconnect.isRetryableIo(e.cause)
        is VfsException -> false
        else -> DavReconnect.isRetryableIo(e)
    }

    /** 重试耗尽：包成面向用户的 [VfsException.Network]（文案带重试次数），并同步会话状态。 */
    private fun finalReadFailure(e: Exception, attempts: Int): Exception {
        // 认证 / 不存在 / 冲突 / 配额 / 协议错误：服务器已明确答复，原样抛出且不改会话状态。
        if (e is VfsException && e !is VfsException.Network) return e
        // XML 解析失败 / 编程错误不是「换条连接就能好」：原样抛出，别伪装成网络错误 ——
        // 否则服务器返回畸形 multistatus 时，用户会看到「无法访问该地址」而去查网络。
        if (e !is VfsException.Network && e !is IOException) return e
        val base = e as? VfsException.Network ?: networkError(e)
        val failure = if (attempts > 1) {
            VfsException.Network(
                base.kind,
                "${base.message ?: base.userMessage}（已重试 ${attempts - 1} 次，可重试）",
                base.cause ?: e,
            )
        } else {
            base
        }
        publishNetworkFailure(failure)
        return failure
    }

    /** 把底层异常归一到 [VfsException.Network]（Kind 供 UI 给出可执行提示）。 */
    private fun networkError(e: Exception): VfsException.Network = when (e) {
        is VfsException.Network -> e
        is UnknownHostException -> VfsException.Network(VfsException.Network.Kind.DNS, "域名解析失败：${cfg.host}", e)
        is SocketTimeoutException -> VfsException.Network(
            VfsException.Network.Kind.TIMEOUT,
            "连接超时：${cfg.host}:${cfg.port}",
            e,
        )
        is IOException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
        else -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
    }

    /**
     * 网络失败 → 会话 [VfsState.Error]。浏览器导航 / 刷新会调用 [connect]，看到 Error 后
     * 重新探测并恢复；不这样做时用户只能退出重进存储。
     */
    private fun publishNetworkFailure(failure: VfsException.Network) {
        _state.value = VfsState.Error(failure.message?.takeIf { it.isNotBlank() } ?: failure.userMessage)
    }

    /** 有请求成功 → 从 Error 恢复 Ready（Idle / Connecting 保持不变）。 */
    private fun markNetworkSuccess() {
        if (_state.value is VfsState.Error) _state.value = VfsState.Ready
    }

    private suspend fun execute(request: Request): Response = withContext(env.dispatchers.vfs) {
        try {
            http.newCall(request).awaitDavResponse().also { markNetworkSuccess() }
        } catch (e: IOException) {
            // 网络失败同步会话状态（含写请求）；是否重试由只读请求的调用方决定。
            throw networkError(e).also { publishNetworkFailure(it) }
        }
    }

    /**
     * 普通请求（PROPFIND / GET / DELETE / MOVE…）的 HTTP 状态 → 异常。
     *
     * 分类与上传落位段共用 [classifyDavStatus]（审计 R6）：状态码 → 异常**类型**只有一份定义，
     * 这里只负责「读请求」的文案（落位段见 [publishFailure]），两边不会各自漂移。
     */
    private fun httpError(r: Response, uri: VfsUri): VfsException = when (classifyDavStatus(r.code)) {
        DavStatusKind.Auth -> VfsException.Auth("认证失败（${r.code}）", r.code)
        DavStatusKind.NotFound -> VfsException.NotFound(uri)
        DavStatusKind.Conflict -> VfsException.Conflict(uri)
        DavStatusKind.Locked -> VfsException.Permission("资源被锁定（423）")
        DavStatusKind.Quota -> VfsException.Quota("服务器空间不足（507）")
        DavStatusKind.Other -> VfsException.ProtocolError("HTTP ${r.code} ${r.message}")
    }

    private fun wrap(e: Exception): VfsException = when (e) {
        is VfsException -> e
        else -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "连接失败", e)
    }

    companion object {
        private val XML: MediaType = "application/xml; charset=utf-8".toMediaType()
        private val BODY_PROPFIND = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop>
              <d:displayname/><d:getcontentlength/><d:getlastmodified/><d:getetag/><d:resourcetype/>
            </d:prop></d:propfind>
        """.trimIndent()
    }

    /**
     * 随机访问读：顺序读走长连接流，seek 时用 Range 重开。
     *
     * **断链透明续读**：流式读取中途超时 / 连接被重置 / 对端提前关流时，丢弃坏连接，
     * 用 `Range: bytes=<pos>-` 从当前 position 重新打开。连续
     * [DavReconnect.maxReaderReconnects] 次「没有任何字节进展」的失败才上报
     * `VfsException.Network`（文案说明已重连几次、可重试）；只要读到过字节就重置连续失败
     * 计数；已解析的总大小（[size]）跨重连保留。
     *
     * **续读必须是同一个版本**（审计 🟡2）：首读时记住 ETag，续读带上 `If-Range`；
     * 服务器若回 200（资源已变 / 不支持 Range）或 Content-Range 里的总大小与首读不同，
     * 说明这份文件已经在服务器上被换掉了 —— 直接报「文件已在服务器上变化，请重新打开」，
     * 绝不把「前半旧版 + 后半新版」拼成一个看起来正常的文件。
     *
     * 并发：`response` / `stream` 与 position 只在 IO dispatcher 上访问（沿用旧结构），
     * [seek] / [close] 只同步丢弃旧流，不引入新的共享状态。
     */
    private class DavReader(
        private val http: OkHttpClient,
        private val url: HttpUrl,
        private val env: VfsEnv,
        private val uri: VfsUri,
        start: Long,
        /** 重连也救不回来时上报会话状态：浏览器刷新会重新 connect。 */
        private val onNetworkFailure: (VfsException.Network) -> Unit,
        /** 读到字节 / 请求成功时恢复会话状态。 */
        private val onNetworkSuccess: () -> Unit,
    ) : VfsReader {

        private var pos: Long = start
        private var response: Response? = null
        private var stream: InputStream? = null
        private var streamPos: Long = start

        /** 自上次真正读到字节以来的连续失败次数；读到字节即清零。 */
        private var consecutiveFailures = 0

        /** 本轮连续失败中已经发起的重连次数（错误文案里的「已重连 N 次」）。 */
        private var reconnects = 0

        override var size: Long? = null
            private set

        /**
         * 首读时绑定的资源版本（ETag）；首读之后**不再更新** —— 更新了就看不出资源变过。
         * 原样暴露给上层（可能是弱 validator，如 `W/"v1"`）。
         */
        override var etag: String? = null
            private set

        /**
         * `If-Range` 专用 validator：只接受**强** ETag。
         *
         * RFC 7233 要求服务端忽略弱 validator 的 `If-Range` 并直接回 200 全量内容 ——
         * 弱 ETag 的服务器（部分 WebDAV / 反向代理会发 `W/"…"`）会因此**每次**续读都
         * 被判成「文件已变化」。这类服务器不发 If-Range，改由总大小校验兜底（见 [ensureStream]）。
         */
        private var ifRangeValidator: String? = null

        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            if (position != pos) {
                pos = position
                closeStream()
                // 新位置是全新一次读取：不把上一段位置的连续失败计数带过来，
                // 否则新位置第一次失败就只剩一次重试机会。
                consecutiveFailures = 0
                reconnects = 0
            }
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            withContext(env.dispatchers.vfs) {
                if (length == 0) return@withContext 0
                readSequential(buffer, offset, length)
            }

        /** 顺序读取的续读循环；单独成函数以明确 Int 返回类型（lambda 尾部 `while(true)` 会被推断成 Unit）。 */
        private suspend fun readSequential(buffer: ByteArray, offset: Int, length: Int): Int {
            while (true) {
                try {
                    ensureStream()
                    val active = stream ?: throw IOException("读取流未就绪")
                    val n = readDavCancellable({ closeStream() }) { active.read(buffer, offset, length) }
                    when {
                        n > 0 -> {
                            pos += n
                            streamPos += n
                            // 有字节进展 = 网络确实恢复了：清零，下一次失败重新从 3 次算。
                            consecutiveFailures = 0
                            reconnects = 0
                            onNetworkSuccess()
                            return n
                        }
                        n == 0 -> return 0
                        else -> {
                            // 干净 EOF：已知总大小却还没读到底，说明响应被中间层提前截断
                            // （有的服务器 / 代理断链时表现为正常 close 而不是抛异常）。
                            val total = size
                            if (total != null && pos < total) {
                                throw EOFException("响应提前结束（$pos/$total）")
                            }
                            return -1
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: VfsException) {
                    // 认证 / 404 / 协议错误（含服务器忽略 Range 返回 200）：重连也不会变好，
                    // 更不能把错位数据交给上层。
                    throw e
                } catch (e: IOException) {
                    closeStream()
                    if (!DavReconnect.isRetryableIo(e)) throw readerFailure(e)
                    if (!awaitReconnectBudget()) throw readerFailure(e)
                }
            }
        }

        /**
         * `readFullyAt`：固定 Range 的位置读，遇到可重试 IO 自动重试**一次**（重新发 Range）。
         * 不走顺序读取的 position，因此不影响共享读指针。
         */
        override suspend fun readFullyAt(position: Long, length: Int): ByteArray =
            withContext(env.dispatchers.vfs) {
                if (position < 0L || length <= 0) throw VfsException.ProtocolError("Range 长度或偏移无效")
                val end = position + length.toLong() - 1L
                if (end < position) throw VfsException.ProtocolError("Range 偏移溢出")
                readRangeWithRetry(position, end, length)
            }

        private suspend fun readRangeWithRetry(position: Long, end: Long, length: Int): ByteArray {
            var attempt = 1
            while (true) {
                try {
                    return readRangeOnce(position, end, length)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: VfsException) {
                    val network = e as? VfsException.Network ?: throw e
                    if (attempt >= READ_FULLY_ATTEMPTS || !DavReconnect.isRetryableIo(network.cause)) {
                        onNetworkFailure(network)
                        throw network
                    }
                    delay(DavReconnect.retryDelayMs(attempt))
                    attempt++
                } catch (e: IOException) {
                    if (attempt >= READ_FULLY_ATTEMPTS || !DavReconnect.isRetryableIo(e)) {
                        val failure = rangeFailure(e, attempt)
                        onNetworkFailure(failure)
                        throw failure
                    }
                    delay(DavReconnect.retryDelayMs(attempt))
                    attempt++
                }
            }
        }

        private suspend fun readRangeOnce(position: Long, end: Long, length: Int): ByteArray {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=$position-$end")
                .get()
                .build()
            // IO 异常交给 readFullyAt：可重试的重新发一次 Range，不可重试的包成 VfsException.Network。
            return http.newCall(req).awaitDavResponse().use { r ->
                validateDavRangeResponse(r.code, r.header("Content-Range"), position, length.toLong())
                val bytes = readDavCancellable({ r.close() }) { readDavBounded(r.body.byteStream(), length) }
                if (size == null) size = parseTotal(r, position, bytes.size.toLong())
                onNetworkSuccess()
                bytes
            }
        }

        /** 登记一次失败并按退避等待；返回 false = 连续失败已达上限，不再续读。 */
        private suspend fun awaitReconnectBudget(): Boolean {
            consecutiveFailures++
            if (consecutiveFailures >= DavReconnect.maxReaderReconnects) return false
            reconnects++
            delay(DavReconnect.retryDelayMs(consecutiveFailures))
            return true
        }

        /** 面向用户的读取失败文案：说明已重连几次、还能不能再试。 */
        private fun readerFailure(e: IOException): VfsException.Network {
            val kind = if (e is SocketTimeoutException || e.message.orEmpty().contains("timed out", ignoreCase = true)) {
                VfsException.Network.Kind.TIMEOUT
            } else {
                VfsException.Network.Kind.UNREACHABLE
            }
            val detail = e.message?.takeIf { it.isNotBlank() } ?: "网络错误"
            val message = if (reconnects > 0) {
                "读取中断：已重连 $reconnects 次，可重试（$detail）"
            } else {
                "读取中断：$detail"
            }
            val failure = VfsException.Network(kind, message, e)
            onNetworkFailure(failure)
            return failure
        }

        private fun rangeFailure(e: IOException, attempts: Int): VfsException.Network {
            val kind = if (e is SocketTimeoutException) {
                VfsException.Network.Kind.TIMEOUT
            } else {
                VfsException.Network.Kind.UNREACHABLE
            }
            val detail = e.message?.takeIf { it.isNotBlank() } ?: "网络错误"
            val retried = if (attempts > 1) "（已重试 ${attempts - 1} 次，可重试）" else ""
            return VfsException.Network(kind, "Range 读取失败：$detail$retried", e)
        }

        private suspend fun ensureStream() = withContext(env.dispatchers.vfs) {
            if (stream != null && streamPos == pos) return@withContext
            closeStream()
            val resuming = pos > 0L
            val req = Request.Builder().url(url)
                .apply {
                    if (resuming) {
                        header("Range", "bytes=$pos-")
                        // 让服务器替我们判「还是不是同一个版本」：ETag 不匹配时它回 200 全量内容，
                        // 而不是拿 Range 从新文件的这个偏移接着读（那才是拼坏文件的路径）。
                        ifRangeValidator?.let { header("If-Range", it) }
                    }
                }
                .get()
                .build()
            // IO 异常交给 read()：可重试的会从当前位置重连，不可重试的再包成 VfsException.Network。
            val r = http.newCall(req).awaitDavResponse()
            if (!r.isSuccessful && r.code != 206) {
                r.close()
                throw when (r.code) {
                    401, 403 -> VfsException.Auth("认证失败（${r.code}）", r.code)
                    404 -> VfsException.NotFound(uri)
                    else -> VfsException.ProtocolError("GET 失败：HTTP ${r.code}")
                }
            }
            // 续读请求拿到 200：两种可能必须分开说，别把「服务器不支持 Range」说成「文件变了」。
            //  - 已经发过 If-Range（强 ETag）仍回 200 → 条件未命中，资源确实变了；
            //  - 从未绑定 validator（首读就带 Range 的续传 / seek 重开）→ 只是服务器没响应 Range。
            // 两种都不能把全量内容当成「从 pos 开始」，更不能把从头的内容悄悄接在前半段后面。
            if (r.code == 200 && resuming) {
                r.close()
                throw if (ifRangeValidator != null) {
                    changedOnServer("续读请求返回了完整内容（HTTP 200），If-Range 未命中")
                } else {
                    VfsException.ProtocolError("服务器未响应 Range 请求（HTTP 200），无法从偏移 $pos 读取")
                }
            }
            if (r.code == 206) {
                try { validateDavRangeResponse(r.code, r.header("Content-Range"), pos, Long.MAX_VALUE) }
                catch (e: Exception) { r.close(); throw e }
            }
            // 版本只在首读时绑定，重连不覆盖 —— 覆盖了就再也看不出资源变过。
            if (etag == null) {
                val validator = r.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                if (validator != null) {
                    etag = validator
                    // 弱 validator 不能用于 If-Range（服务端会忽略条件并回 200，见 [ifRangeValidator]）
                    if (!validator.startsWith("W/", ignoreCase = true)) ifRangeValidator = validator
                }
            }
            response = r
            stream = r.body.byteStream()
            streamPos = pos
            // 总大小是资源版本的一部分：首读解析出来后固定，重连发现变了说明读的已是另一个文件，
            // 继续拼只会产出「旧版 + 新版」的损坏内容。
            val total = parseTotal(r, pos, null)
            val known = size
            if (total != null) {
                if (known != null && known != total) {
                    closeStream()
                    throw changedOnServer("文件大小已从 $known 变成 $total")
                }
                size = total
            }
        }

        /**
         * 续读时发现「服务器上已经是另一个版本」。
         *
         * 刻意报 [VfsException.ProtocolError] 而不是 Network：**不可重试** ——
         * 再重连多少次，旧偏移也不会重新和内容对上（[readSequential] 对非 IO 异常不重试）。
         */
        private fun changedOnServer(detail: String): VfsException = VfsException.ProtocolError(
            "文件已在服务器上变化，请重新打开（${uri.displayPath}：$detail）",
        )

        private fun parseTotal(r: Response, start: Long, read: Long?): Long? {
            val cr = r.header("Content-Range")           // bytes 0-1023/4096
            val total = cr?.substringAfterLast('/')?.toLongOrNull()
            if (total != null && total > 0) return total
            val len = r.header("Content-Length")?.toLongOrNull()
            if (len != null && start == 0L) return len
            return null
        }

        private fun closeStream() {
            runCatching { stream?.close() }
            runCatching { response?.close() }
            stream = null
            response = null
        }

        override fun close() = closeStream()

        companion object {
            /** readFullyAt 的总尝试次数：首次 + 1 次重试（单次 Range 请求，不需要 3 次）。 */
            private const val READ_FULLY_ATTEMPTS = 2
        }
    }

    /** 流式上传：write() 写入管道，OkHttp 在另一协程读管道发 HTTP（背压天然生效）。
     *  默认先 PUT 到同目录临时名，commit 时 MOVE 成正式名（原子替换）；
     *  服务器拒绝临时名时（[mode] = Direct）直接 PUT 正式名。
     *  Direct 档只允许写**目标不存在**的文件（见 [directWritePolicy]），失败时清掉半成品。 */
    private class DavWriter(
        private val http: OkHttpClient,
        private val partUrl: HttpUrl,
        private val finalUrl: HttpUrl,
        /** 目标路径（只用于落位失败的文案：用户要能看出是哪个文件没保存成功）。 */
        private val targetPath: String,
        /** 临时名策略；Direct = 服务器不接受任何临时名，直接写正式名（无原子替换）。 */
        private val mode: UploadMode,
        scope: CoroutineScope,
        private val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        private val expectedSize: Long?,
        /** Direct 档新建文件时为 true：失败清理可以直接删正式名（本次新建，删了不丢用户数据）。 */
        private val cleanUpFinalOnFailure: Boolean,
        /**
         * 统一请求入口（`WebDavVfs.execute`）：可取消，且把 IOException 归一成
         * [VfsException.Network] 并同步会话状态。落位用的 MOVE / COPY 必须走它 ——
         * 旧实现直接 `newCall(...).execute()`，既不可取消，也把「网络断了」说成「不支持 MOVE」。
         */
        private val executeRequest: suspend (Request) -> Response,
        /** HTTP 拒绝上传时回调（清探测缓存，让下次重探）。
         *  取消 / 用户 abort 不回调 —— 那不是「服务器行为变了」。 */
        private val onUploadRejected: () -> Unit,
        /** 上传因网络（断网 / 超时）失败时上报会话状态；上传本身不自动重试。 */
        private val onNetworkFailure: (VfsException.Network) -> Unit,
        /** 上传成功时恢复会话状态。 */
        private val onNetworkSuccess: () -> Unit,
    ) : VfsWriter {

        /** 是否需要先写临时文件再 MOVE。 */
        private val usePart: Boolean get() = mode != UploadMode.Direct

        /** 实际 PUT 的目标：支持临时名时写临时文件，否则直接写正式名。 */
        private val uploadUrl: HttpUrl get() = if (usePart) partUrl else finalUrl

        private val pipeIn = PipedInputStream(PIPE_BUFFER)
        private val pipeOut = PipedOutputStream(pipeIn)
        private var written = 0L

        @Volatile
        private var finished = false

        /** 当前 PUT 的 OkHttp Call：取消 / 失败清理时用它立即中止 HTTP（管道关闭不可靠） */
        @Volatile
        private var call: Call? = null

        private val upload: Deferred<Response> = scope.async(Dispatchers.IO) {
            val body = object : RequestBody() {
                override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                override fun contentLength(): Long = expectedSize ?: -1L
                override fun writeTo(sink: BufferedSink) {
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = try {
                            pipeIn.read(buf)
                        } catch (e: IOException) {
                            break
                        }
                        if (n < 0) break
                        sink.write(buf, 0, n)
                    }
                }
            }
            val c = http.newCall(Request.Builder().url(uploadUrl).put(body).build())
            call = c
            try {
                c.awaitDavResponse()
            } finally {
                call = null
                runCatching { pipeIn.close() }
            }
        }

        override val writtenBytes: Long get() = written
        override val resumable: Resumability get() = Resumability.NONE

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            try {
                kotlinx.coroutines.runInterruptible(Dispatchers.IO) { pipeOut.write(buffer, offset, length) }
            } catch (e: IOException) {
                // 管道被关通常只是**结果**：PUT 协程已经因为断网 / 超时 / 5xx／被拒而结束，
                // OkHttp 随即关掉请求体管道。真正的异常留在 [upload] 里没人读，
                // 只报「Pipe closed」会把「网络断了」说成「本地上传中断」，用户查错方向全错。
                uploadFailure()?.let { failure ->
                    reportUploadNetworkFailure(failure.cause)
                    throw failure
                }
                throw VfsException.Io("上传中断：${e.message}", e)
            }
            written += length
        }

        /**
         * 取上传协程携带的真实失败原因（断网 / 超时 / 被拒）；成功 / 仍在进行 / 被取消返回 null。
         *
         * 取消不算「真实失败原因」（那是用户自己停的），保持原来的管道错误语义。
         * `async` 的 finally 先关 `pipeIn` 再交给 Job 完成，两个动作之间有极短窗口：
         * 这里稍等它落定，否则 write() 仍会抢在 Deferred 完成前只看到「Pipe closed」。
         */
        private suspend fun uploadFailure(): VfsException? {
            completionFailure()?.let { return asUploadFailure(it) }
            kotlinx.coroutines.withTimeoutOrNull(PIPE_SETTLE_MS) { upload.join() }
            return completionFailure()?.let { asUploadFailure(it) }
        }

        /** 上传协程已落定时的完成异常（未完成时 `getCompletionExceptionOrNull` 会抛 IllegalStateException）。 */
        private fun completionFailure(): Throwable? =
            if (upload.isCompleted) upload.getCompletionExceptionOrNull() else null

        private fun asUploadFailure(cause: Throwable): VfsException? {
            if (cause is kotlinx.coroutines.CancellationException) return null
            return cause as? VfsException ?: VfsException.Io("上传中断：${cause.message}", cause)
        }

        override suspend fun flush() {
            runCatching { pipeOut.flush() }
        }

        override suspend fun commit() {
            if (finished) return
            finished = true
            runCatching { pipeOut.close() }
            val resp = try {
                upload.await()
            } catch (e: Exception) {
                // PUT 中途失败（网络断 / 取消）：清掉半成品再抛。
                // 用户取消不算「服务器行为变了」，不失效探测缓存（v2.7.6，审计 🔵1）。
                runCatching { cleanupAfterFailure() }
                if (e !is kotlinx.coroutines.CancellationException) notifyUploadRejected()
                if (e !is kotlinx.coroutines.CancellationException) reportUploadNetworkFailure(e)
                throw e
            }
            resp.use { r ->
                if (!r.isSuccessful) {
                    runCatching { cleanupAfterFailure() }
                    // HTTP 拒绝：可能服务器配置 / 网关策略变了 → 让下次上传重新探测临时名
                    notifyUploadRejected()
                    throw when (r.code) {
                        401, 403 -> VfsException.Auth("上传被拒绝（${r.code}）", r.code)
                        405 -> VfsException.ProtocolError(
                            "PUT 失败：HTTP 405。服务器拒绝向该路径写入（可能是只读挂载、" +
                                "或网关未放行 PUT 方法）：${finalUrl.encodedPath}",
                        )
                        507 -> VfsException.Quota("服务器空间不足（507）")
                        else -> VfsException.ProtocolError("PUT 失败：HTTP ${r.code} ${r.message}")
                    }
                }
            }
            if (!usePart) {
                // 直接写正式名：没有临时文件可 MOVE，到此即完成。
                onNetworkSuccess()
                Logx.d("WebDavVfs", "uploaded ${finalUrl.encodedPath} ($written bytes, direct)")
                return
            }
            // 原子落位：MOVE part → 目标；**只有方法级不支持（405/501）**才退化为 COPY + DELETE。
            // 其余失败按真实状态上报（认证 / 锁定 / 配额 / 网关 5xx）：旧实现一律说
            // 「服务器不支持 MOVE/COPY」，把「没权限」「空间满了」全糊成同一句话。
            val move = try {
                publishPart("MOVE")
            } catch (e: Throwable) {
                // 落位失败（含取消）：临时件已无价值，清掉别在服务器上留垃圾；
                // 清理请求本身吞掉异常，绝不能盖住真正原因。
                runCatching { cleanupAfterFailure() }
                throw e
            }
            if (move.outcome == DavPublishOutcome.MethodUnsupported) {
                val copy = try {
                    publishPart("COPY")
                } catch (e: Throwable) {
                    // COPY 的真实原因必须带出来（认证 / 锁定 / 配额 / 网络），别再说「不支持」。
                    runCatching { cleanupAfterFailure() }
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    throw VfsException.ProtocolError(copyFallbackFailure(move.code, e), e)
                }
                if (copy.outcome == DavPublishOutcome.MethodUnsupported) {
                    runCatching { cleanupAfterFailure() }
                    throw VfsException.ProtocolError(
                        copyFallbackFailure(move.code, publishFailure("COPY", copy.code, targetPath)),
                    )
                }
                // COPY 成功：源临时件不会被带走（那是 MOVE 的语义），显式删掉
                runCatching { cleanupAfterFailure() }
            }
            onNetworkSuccess()
            Logx.d("WebDavVfs", "uploaded ${finalUrl.encodedPath} ($written bytes)")
        }

        /** 上传协程的真实网络异常 → 会话状态 Error（上传不自动重试，见 `docs/WEBDAV-RECONNECT.md`）。 */
        private fun reportUploadNetworkFailure(cause: Throwable?) {
            val io = cause as? IOException ?: return
            onNetworkFailure(
                VfsException.Network(
                    if (io is SocketTimeoutException) {
                        VfsException.Network.Kind.TIMEOUT
                    } else {
                        VfsException.Network.Kind.UNREACHABLE
                    },
                    "上传中断：${io.message ?: "网络错误"}",
                    io,
                ),
            )
        }

        /** 落位结果：[DavPublishOutcome.Ok] 或 [DavPublishOutcome.MethodUnsupported]（附带状态码）。 */
        private data class PublishStep(val outcome: DavPublishOutcome, val code: Int)

        /**
         * 把临时件发布成正式名（MOVE / COPY）。
         *
         * 走 [executeRequest]：可取消（用户 abort 立刻中断），IOException 归一成
         * [VfsException.Network] 并同步会话状态。旧实现用同步 `newCall(...).execute()`
         * 外加 `catch (e) { false }`，把网络失败 / 401 / 423 / 507 全部降级成
         * 「服务器不支持 MOVE/COPY」—— 用户据此去改服务器，方向全错。
         *
         * @return 2xx → [DavPublishOutcome.Ok]；405/501 → [DavPublishOutcome.MethodUnsupported]
         * @throws VfsException 其余状态按 [publishFailure] 归一后抛出（不再吞掉）
         */
        private suspend fun publishPart(method: String): PublishStep {
            val request = Request.Builder().url(partUrl).method(method, null)
                // 覆盖语义与上传意图一致（用户就是要保存到这个路径）
                .header("Destination", finalUrl.toString())
                .header("Overwrite", "T")
                .build()
            executeRequest(request).use { r ->
                val outcome = classifyPublishResponse(r.code)
                if (outcome == DavPublishOutcome.Failed) throw publishFailure(method, r.code, targetPath)
                return PublishStep(outcome, r.code)
            }
        }

        /** 探测缓存失效回调只触发一次（commit 的失败路径不会重复通知）。 */
        @Volatile
        private var rejectedNotified = false

        private fun notifyUploadRejected() {
            if (rejectedNotified) return
            rejectedNotified = true
            runCatching { onUploadRejected() }
        }

        /**
         * 清理本次未完成的上传。
         *
         * - 写临时名：删临时件（安全，正式名从未被碰过）。
         * - Direct 档新建文件（[cleanUpFinalOnFailure]）：删正式名 —— 那个路径本来是空的，
         *   删掉只会回收半成品，不会丢用户数据。
         * - Direct 档其余情况**绝不删**：正式名上可能还躺着用户的原文件，PUT 若在写入前
         *   就被拒（405/403），原文件是完好的，删掉等于把「上传失败」升级成「原文件也没了」。
         *   （覆盖已有文件的 Direct 上传已在 [openWrite] 前置拒绝，正常走不到这里。）
         */
        private fun cleanupAfterFailure() {
            if (usePart) {
                runCatching {
                    http.newCall(Request.Builder().url(partUrl).delete().build()).execute().close()
                }
            } else if (cleanUpFinalOnFailure) {
                runCatching {
                    http.newCall(Request.Builder().url(finalUrl).delete().build()).execute().close()
                }
            }
        }

        override suspend fun abort() {
            finished = true
            // abort 之前上传可能已经真失败了（断网 / 服务器拒绝）：那条原因同样不该被吞掉，
            // 必须在 cancel() **之前**取一次 —— cancel 之后只会看到取消异常。
            // 记日志便于区分「用户主动取消」与「其实早就失败、只是现在才来收尾」。
            val priorFailure = completionFailure()?.takeIf {
                it !is kotlinx.coroutines.CancellationException
            }
            runCatching { pipeOut.close() }
            runCatching { pipeIn.close() }
            runCatching { call?.cancel() }          // 立即中止 HTTP，不等管道
            priorFailure?.let { Logx.w("WebDavVfs", "上传在服务端失败过：${finalUrl.encodedPath}", it) }
            upload.cancel()
            runCatching { kotlinx.coroutines.withTimeoutOrNull(2000) { upload.join() } }
            cleanupAfterFailure()
        }

        override fun close() {
            // 传输中途失败（非取消）：取消请求并清掉半成品 .part；成功 / 已取消路径无需处理
            if (!finished) {
                finished = true
                runCatching { call?.cancel() }
                runCatching { pipeOut.close() }
                runCatching { pipeIn.close() }
                upload.cancel()
                cleanupAfterFailure()
            }
        }

        companion object {
            private const val PIPE_BUFFER = 512 * 1024

            /** write() 遇到管道错误后，等上传协程落定以取真实原因的上限（仅错误路径）。 */
            private const val PIPE_SETTLE_MS = 1_000L
        }
    }
}

/** 协议工厂（注册到 VfsRegistry）。 */
class WebDavVfsFactory : VfsFactory {
    override val scheme: String get() = "dav"

    override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
        WebDavVfs(
            cfg = DavConfig.from(config, secret, env.userAgent(), trustSelfSignedDefault = env.trustSelfSignedDefault()),
            env = env,
        )
}
