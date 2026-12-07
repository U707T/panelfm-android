package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.VfsException
import com.u707t.panelfm.core.vfs.VfsLocator
import com.u707t.panelfm.core.vfs.VfsReader
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.local.LocalVfs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Read-only shares use a revocable, per-start capability URL and one selected interface. */
class RemoteHttpServer(
    private val locator: VfsLocator,
    private val protectedRoots: List<File> = emptyList(),
    private val bindAddress: () -> InetAddress = { lanAddress() },
) {
    private class Client(val socket: Socket) {
        val job = Job()
        val acceptedAt = System.nanoTime()
        @Volatile var progressAt = acceptedAt
        @Volatile var headersRead = false
        @Volatile var reader: VfsReader? = null
        fun revoke() {
            job.cancel()
            runCatching { socket.close() }
            runCatching { reader?.close() }
        }
    }
    private class Share(val socket: ServerSocket, val root: VfsUri, val token: String) {
        @Volatile var active = true
        val clients = ConcurrentHashMap<Socket, Client>()
        val timer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "panelfm-remote-timeouts").apply { isDaemon = true }
        }
    }
    @Volatile private var share: Share? = null
    @Volatile private var currentUrl = ""
    val running: Boolean get() = share?.active == true
    val url: String get() = currentUrl
    val servedRoot: VfsUri? get() = share?.root

    @Synchronized
    fun start(root: VfsUri): String? {
        if (running) return currentUrl
        var socket: ServerSocket? = null
        return runCatching {
            val vfs = locator.find(root) ?: error("会话不可用")
            require(root.scheme != "local" || root.authority !in setOf("app", "root")) {
                "应用私有目录和系统根目录不能用于远程分享"
            }
            require(vfs is LocalVfs || !vfs.capabilities.symlinks) {
                "此存储无法验证符号链接边界，请先复制到本地再分享"
            }
            if (vfs is LocalVfs) checkedLocalSharePath(vfs, root, root, protectedRoots)
            val address = bindAddress()
            socket = ServerSocket().apply { bind(InetSocketAddress(address, 0)); soTimeout = 1000 }
            val token = ByteArray(32).also { SecureRandom().nextBytes(it) }
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            val session = Share(socket!!, root, token)
            share = session
            currentUrl = "http://${address.hostAddress}:${socket!!.localPort}/$token/"
            session.timer.scheduleAtFixedRate({
                val now = System.nanoTime()
                session.clients.values.forEach { client ->
                    val headersExpired = !client.headersRead && now - client.acceptedAt > TimeUnit.SECONDS.toNanos(10)
                    val stalled = now - client.progressAt > TimeUnit.SECONDS.toNanos(30)
                    if (headersExpired || stalled) client.revoke()
                }
            }, 1, 1, TimeUnit.SECONDS)
            Thread({ serve(session) }, "panelfm-remote").apply { isDaemon = true; start() }
            // Capability URLs must never be written to logs.
            Logx.i("RemoteHttp", "read-only share started")
            currentUrl
        }.getOrElse {
            runCatching { socket?.close() }
            share?.let { session -> session.active = false; session.timer.shutdownNow() }
            share = null
            currentUrl = ""
            Logx.w("RemoteHttp", "start failed: ${it.message}")
            null
        }
    }

    @Synchronized
    fun stop() {
        val old = share ?: return
        old.active = false
        share = null
        currentUrl = ""
        runCatching { old.socket.close() }
        old.clients.values.forEach { it.revoke() }
        old.timer.shutdownNow()
    }

    private fun serve(session: Share) {
        while (session.active) {
            val socket = runCatching { session.socket.accept() }.getOrNull() ?: continue
            val client = Client(socket)
            synchronized(this) {
                if (share !== session || !session.active || session.clients.size >= MAX_CLIENTS) {
                    socket.close()
                    return@synchronized
                }
                session.clients[socket] = client
            }
            if (socket.isClosed) continue
            Thread({
                try {
                    socket.soTimeout = 10_000
                    handle(session, client)
                } catch (_: Exception) {
                    // Malformed, cancelled and timed-out clients have no user-visible side effects.
                } finally {
                    client.revoke()
                    session.clients.remove(socket)
                }
            }, "panelfm-remote-conn").apply { isDaemon = true; start() }
        }
    }

    private fun requireActive(session: Share, client: Client) {
        if (!session.active || share !== session || client.socket.isClosed) throw IOException("Share stopped")
    }

    private fun handle(session: Share, client: Client) {
        val input = BufferedInputStream(client.socket.getInputStream())
        val out = BufferedOutputStream(client.socket.getOutputStream())
        val request = readRemoteLine(input, 4096) ?: return
        val parts = request.split(' ')
        if (parts.size != 3 || parts[0] != "GET" || !parts[2].startsWith("HTTP/1.")) {
            respond(out, 405, "text/plain", ByteArray(0)); return
        }
        var total = request.length
        var complete = false
        repeat(100) {
            if (!complete) {
                val line = readRemoteLine(input, 4096) ?: throw IOException("Incomplete headers")
                total += line.length + 2
                if (total > 16 * 1024) throw IOException("Headers too large")
                if (line.isEmpty()) complete = true
            }
        }
        if (!complete) throw IOException("Too many headers")
        client.headersRead = true
        client.progressAt = System.nanoTime()
        requireActive(session, client)
        val path = authorizedRemotePath(parts[1], session.token)
        // 授权在路径解析之前完成：未授权请求既不读 VFS，也不返回任何资源内容。
        if (path == null) { respond(out, 403, "text/plain", ByteArray(0)); return }
        // 内置 UI 资源只在 token 校验通过后下发；不触碰 VFS。
        val asset = RemoteUi.asset(path)
        if (asset != null) {
            requireActive(session, client)
            respond(out, 200, asset.contentType, asset.body.toByteArray())
            return
        }
        if (RemoteUi.isReservedPath(path)) { respond(out, 404, "text/plain", ByteArray(0)); return }
        val query = parts[1].substringAfter('?', "")
        val target = if (path == "/") session.root else session.root.resolve(path.trimStart('/'))
        val vfs = locator.find(target)
        if (vfs == null) {
            if (!session.active) return
            respondRemoteError(out, session, path, 503, "共享暂不可用", "当前分享的存储已断开，请回到 PanelFM 重新启动远程管理。")
            return
        }
        val meta = try {
            runBlocking(client.job) {
                checkBoundary(session, vfs, target)
                vfs.stat(target)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!session.active) return
            // 只区分「没权限」与「不存在/其它读取失败」，不向浏览器暴露异常原文或 VFS 绝对路径。
            val denied = failure is VfsException.Permission || failure is SecurityException
            respondRemoteError(
                out,
                session,
                path,
                if (denied) 403 else 404,
                if (denied) "没有权限访问" else "无法打开此位置",
                if (denied) "该位置的访问被拒绝。" else "路径不存在，或已被移动。",
            )
            return
        }
        requireActive(session, client)
        if (meta.isSymlink) { respond(out, 403, "text/plain", ByteArray(0)); return }
        if (meta.isDirectory) {
            val items = try {
                runBlocking(client.job) { vfs.list(target) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!session.active) return
                respondRemoteError(out, session, path, 500, "读取目录失败", "存储返回了错误，请稍后重试。")
                return
            }
            requireActive(session, client)
            val visible = items.filterNot { it.isSymlink }
            val sort = parseRemoteSort(query)
            val rows = remoteDirectoryRows(visible, sort)
            val html = RemoteUi.directoryPage(session.token, path, rows, visible.size, sort)
            respond(out, 200, "text/html; charset=utf-8", html.toByteArray())
        } else {
            // 只有白名单扩展名 inline；`?download=1` 或其它类型一律 attachment。
            val forceDownload = hasRemoteDownloadFlag(query)
            val previewType = if (forceDownload) null else previewContentType(meta.name)
            val reader = try {
                runBlocking(client.job) {
                    checkBoundary(session, vfs, target)
                    vfs.openRead(target)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!session.active) return
                respondRemoteError(out, session, path, 500, "无法读取文件", "存储返回了错误，请稍后重试。")
                return
            }
            client.reader = reader
            try {
                requireActive(session, client)
                val contentType = previewType ?: "application/octet-stream"
                out.write("HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\n".toByteArray())
                if (meta.size >= 0) out.write("Content-Length: ${meta.size}\r\n".toByteArray())
                out.write(("Content-Disposition: ${remoteContentDisposition(meta.name, previewType != null)}\r\n").toByteArray())
                out.write(("Content-Security-Policy: ${RemoteUi.CSP}\r\n").toByteArray())
                out.write("Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n".toByteArray())
                val buffer = ByteArray(64 * 1024)
                var emptyReads = 0
                while (true) {
                    requireActive(session, client)
                    val n = runBlocking(client.job) { reader.read(buffer, 0, buffer.size) }
                    if (n < 0) break
                    if (n == 0) {
                        if (++emptyReads >= 3) throw IOException("Reader made no progress")
                        continue
                    }
                    emptyReads = 0
                    requireActive(session, client)
                    out.write(buffer, 0, n)
                    out.flush()
                    client.progressAt = System.nanoTime()
                }
            } finally {
                client.reader = null
                runCatching { reader.close() }
            }
        }
    }

    private suspend fun checkBoundary(session: Share, vfs: VirtualFileSystem, target: VfsUri) {
        if (vfs is LocalVfs) {
            checkedLocalSharePath(vfs, session.root, target, protectedRoots)
        } else {
            require(!vfs.capabilities.symlinks) { "Unverifiable remote symlink boundary" }
            var current = session.root
            require(!vfs.stat(current).isSymlink)
            val relative = target.path.removePrefix(session.root.path.trimEnd('/')).trim('/')
            for (part in relative.split('/').filter { it.isNotEmpty() }) {
                current = current.child(part)
                require(!vfs.stat(current).isSymlink)
            }
        }
    }

    private fun respondRemoteError(
        out: BufferedOutputStream,
        session: Share,
        path: String,
        code: Int,
        title: String,
        message: String,
    ) {
        if (!session.active) return
        respond(out, code, "text/html; charset=utf-8", RemoteUi.errorPage(session.token, path, title, message).toByteArray())
    }

    private fun respond(out: BufferedOutputStream, code: Int, mime: String, bytes: ByteArray) {
        out.write(("HTTP/1.1 $code\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Security-Policy: ${RemoteUi.CSP}\r\n" +
            "X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(bytes)
        out.flush()
    }

    private companion object {
        const val MAX_CLIENTS = 8
        fun lanAddress(): InetAddress = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
        }.getOrNull() ?: InetAddress.getLoopbackAddress()
    }
}

internal fun checkedLocalSharePath(vfs: LocalVfs, root: VfsUri, target: VfsUri, protectedRoots: List<File>) {
    val base = File(vfs.absolutePath(root)).toPath().toRealPath()
    val candidate = File(vfs.absolutePath(target)).toPath()
    val real = candidate.toRealPath()
    require(real.startsWith(base)) { "Path outside share" }
    require(protectedRoots.none { real.startsWith(it.canonicalFile.toPath()) || base.startsWith(it.canonicalFile.toPath()) }) {
        "Private application data cannot be shared"
    }
    var cursor = candidate
    while (cursor != null && cursor != base) {
        require(!Files.isSymbolicLink(cursor)) { "Symbolic links cannot be shared" }
        cursor = cursor.parent
    }
}

internal fun readRemoteLine(input: java.io.InputStream, maxBytes: Int): String? {
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b < 0) return if (bytes.size() == 0) null else throw IOException("Incomplete HTTP line")
        if (b == 10) return bytes.toString("ISO-8859-1").removeSuffix("\r")
        if (bytes.size() >= maxBytes) throw IOException("HTTP line too long")
        bytes.write(b)
    }
}

internal fun authorizedRemotePath(requestTarget: String, token: String): String? {
    val raw = requestTarget.substringBefore('?')
    if (!raw.startsWith('/')) return null
    val supplied = raw.removePrefix("/").substringBefore('/')
    if (!MessageDigest.isEqual(supplied.toByteArray(), token.toByteArray())) return null
    if (raw != "/$token" && !raw.startsWith("/$token/")) return null
    return normalizeRemotePath(decodeRemotePath(raw.removePrefix("/$token").ifEmpty { "/" }))
}

internal fun decodeRemotePath(raw: String): String =
    runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)

internal fun normalizeRemotePath(raw: String): String? {
    if (raw.any { it == '\u0000' || it == '\\' || it.code < 32 }) return null
    val segments = ArrayDeque<String>()
    for (seg in raw.split('/')) {
        when (seg) {
            "", "." -> Unit
            ".." -> if (segments.isEmpty()) return null else segments.removeLast()
            else -> segments.addLast(seg)
        }
    }
    return "/" + segments.joinToString("/")
}
