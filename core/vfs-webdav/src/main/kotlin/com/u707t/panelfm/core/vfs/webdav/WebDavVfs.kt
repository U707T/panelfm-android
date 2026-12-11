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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    override suspend fun connect() {
        _state.value = VfsState.Connecting
        try {
            propfind(VfsUri.of(scheme, "${cfg.host}:${cfg.port}", "/"), depth = 0)
            _state.value = VfsState.Ready
        } catch (e: Exception) {
            _state.value = VfsState.Error((e as? VfsException)?.userMessage ?: (e.message ?: "连接失败"))
            throw wrap(e)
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

    override suspend fun exists(uri: VfsUri): Boolean =
        runCatching { stat(uri) }.isSuccess

    private suspend fun propfind(uri: VfsUri, depth: Int): List<FileMetadata> {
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
                    return list.map { it.copy(uri = ensureAuthority(it.uri, uri)) }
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
        DavReader(http, DavHttp.url(cfg, uri.path), env, uri, offset)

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
            mode = mode,
            scope = scope,
            dispatcher = env.dispatchers.vfs,
            expectedSize = size,
            // Direct 档新建文件：失败时删掉半成品（路径本来是空的，删了不会丢用户数据）
            cleanUpFinalOnFailure = mode == UploadMode.Direct && targetExists == false,
            // 真实上传被 HTTP 拒绝 → 清掉该目录的探测缓存，下次重新探测（v2.7.6，审计 🔵1）
            onUploadRejected = { uploadModes.remove(dirOfPath(uri.path)) },
        )
    }

    override fun close() {
        // 只释放连接，不销毁 dispatcher：会话被空闲回收后仍可复用（下次调用自动重连）
        _state.value = VfsState.Idle
        runCatching { http.dispatcher.cancelAll() }
        runCatching { http.connectionPool.evictAll() }
    }

    // ------------------------------------------------------------------ 工具

    private suspend fun execute(request: Request): Response = withContext(env.dispatchers.vfs) {
        try {
            http.newCall(request).awaitDavResponse()
        } catch (e: UnknownHostException) {
            throw VfsException.Network(VfsException.Network.Kind.DNS, "域名解析失败：${cfg.host}", e)
        } catch (e: SocketTimeoutException) {
            throw VfsException.Network(VfsException.Network.Kind.TIMEOUT, "连接超时：${cfg.host}:${cfg.port}", e)
        } catch (e: IOException) {
            throw VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
        }
    }

    private fun httpError(r: Response, uri: VfsUri): VfsException = when (r.code) {
        401, 403 -> VfsException.Auth("认证失败（${r.code}）", r.code)
        404 -> VfsException.NotFound(uri)
        409 -> VfsException.Conflict(uri)
        423 -> VfsException.Permission("资源被锁定（423）")
        507 -> VfsException.Quota("服务器空间不足（507）")
        else -> VfsException.ProtocolError("HTTP ${r.code} ${r.message}")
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

    /** 随机访问读：顺序读走长连接流，seek 时用 Range 重开。 */
    private class DavReader(
        private val http: OkHttpClient,
        private val url: HttpUrl,
        private val env: VfsEnv,
        private val uri: VfsUri,
        start: Long,
    ) : VfsReader {

        private var pos: Long = start
        private var response: Response? = null
        private var stream: InputStream? = null
        private var streamPos: Long = start

        override var size: Long? = null
            private set

        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            if (position != pos) {
                pos = position
                closeStream()
            }
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            withContext(env.dispatchers.vfs) {
                ensureStream()
                val active = stream!!; val n = readDavCancellable({ closeStream() }) { active.read(buffer, offset, length) }
                if (n > 0) {
                    pos += n
                    streamPos += n
                }
                n
            }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray =
            withContext(env.dispatchers.vfs) {
                if (position < 0L || length <= 0) throw VfsException.ProtocolError("Range 长度或偏移无效")
                val end = position + length.toLong() - 1L
                if (end < position) throw VfsException.ProtocolError("Range 偏移溢出")
                val req = Request.Builder().url(url)
                    .header("Range", "bytes=$position-$end")
                    .get()
                    .build()
                http.newCall(req).awaitDavResponse().use { r ->
                    validateDavRangeResponse(r.code, r.header("Content-Range"), position, length.toLong())
                    val bytes = readDavCancellable({ r.close() }) { readDavBounded(r.body.byteStream(), length) }
                    if (size == null) size = parseTotal(r, position, bytes.size.toLong())
                    bytes
                }
            }

        private suspend fun ensureStream() = withContext(env.dispatchers.vfs) {
            if (stream != null && streamPos == pos) return@withContext
            closeStream()
            val req = Request.Builder().url(url)
                .apply { if (pos > 0) header("Range", "bytes=$pos-") }
                .get()
                .build()
            val r = try {
                http.newCall(req).awaitDavResponse()
            } catch (e: IOException) {
                throw VfsException.Network(VfsException.Network.Kind.UNREACHABLE, e.message ?: "网络错误", e)
            }
            if (!r.isSuccessful && r.code != 206) {
                r.close()
                throw when (r.code) {
                    401, 403 -> VfsException.Auth("认证失败（${r.code}）", r.code)
                    404 -> VfsException.NotFound(uri)
                    else -> VfsException.ProtocolError("GET 失败：HTTP ${r.code}")
                }
            }
            // 请求了 Range 却拿到 200：流会从文件头开始，与 pos 定位不符——
            // 照读会把错位数据交给上层（编辑器 / 播放器），宁可直接报错
            if (r.code == 200 && pos > 0L) {
                r.close()
                throw VfsException.ProtocolError("服务器未响应 Range 请求（HTTP 200），无法从偏移 $pos 读取")
            }
            if (r.code == 206) {
                try { validateDavRangeResponse(r.code, r.header("Content-Range"), pos, Long.MAX_VALUE) }
                catch (e: Exception) { r.close(); throw e }
            }
            response = r
            stream = r.body.byteStream()
            streamPos = pos
            if (size == null) size = parseTotal(r, pos, null)
        }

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
    }

    /** 流式上传：write() 写入管道，OkHttp 在另一协程读管道发 HTTP（背压天然生效）。
     *  默认先 PUT 到同目录临时名，commit 时 MOVE 成正式名（原子替换）；
     *  服务器拒绝临时名时（[mode] = Direct）直接 PUT 正式名。
     *  Direct 档只允许写**目标不存在**的文件（见 [directWritePolicy]），失败时清掉半成品。 */
    private class DavWriter(
        private val http: OkHttpClient,
        private val partUrl: HttpUrl,
        private val finalUrl: HttpUrl,
        /** 临时名策略；Direct = 服务器不接受任何临时名，直接写正式名（无原子替换）。 */
        private val mode: UploadMode,
        scope: CoroutineScope,
        private val dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        private val expectedSize: Long?,
        /** Direct 档新建文件时为 true：失败清理可以直接删正式名（本次新建，删了不丢用户数据）。 */
        private val cleanUpFinalOnFailure: Boolean,
        /** HTTP 拒绝上传时回调（清探测缓存，让下次重探）。
         *  取消 / 用户 abort 不回调 —— 那不是「服务器行为变了」。 */
        private val onUploadRejected: () -> Unit,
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
                throw uploadFailure() ?: VfsException.Io("上传中断：${e.message}", e)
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
                Logx.d("WebDavVfs", "uploaded ${finalUrl.encodedPath} ($written bytes, direct)")
                return
            }
            // 原子落位：MOVE part → 目标；个别服务器不支持 MOVE 时退化为 COPY + DELETE
            val moved = movePart(overwrite = true)
            if (!moved) {
                val copied = copyPart(overwrite = true)
                if (!copied) {
                    runCatching { cleanupAfterFailure() }
                    throw VfsException.ProtocolError("保存失败：服务器不支持 MOVE/COPY")
                }
                runCatching { cleanupAfterFailure() }
            }
            Logx.d("WebDavVfs", "uploaded ${finalUrl.encodedPath} ($written bytes)")
        }

        private fun movePart(overwrite: Boolean): Boolean = try {
            http.newCall(
                Request.Builder().url(partUrl).method("MOVE", null)
                    .header("Destination", finalUrl.toString())
                    .header("Overwrite", if (overwrite) "T" else "F")
                    .build()
            ).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }

        private fun copyPart(overwrite: Boolean): Boolean = try {
            http.newCall(
                Request.Builder().url(partUrl).method("COPY", null)
                    .header("Destination", finalUrl.toString())
                    .header("Overwrite", if (overwrite) "T" else "F")
                    .build()
            ).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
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
