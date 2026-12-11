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
import kotlinx.coroutines.withTimeoutOrNull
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
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Read-only shares use a revocable, per-start capability URL and one selected interface. */
class RemoteHttpServer(
    private val locator: VfsLocator,
    private val protectedRoots: List<File> = emptyList(),
    private val bindAddress: () -> InetAddress = { lanAddress() },
) {
    private class Client(val socket: Socket, private val session: Share) {
        val job = Job()
        val acceptedAt = System.nanoTime()
        @Volatile var progressAt = acceptedAt
        @Volatile var headersRead = false
        @Volatile var reader: VfsReader? = null
        fun revoke() {
            // 槽位与线程解耦（审计 🟡7）：旧实现只在 handler 线程的 finally 里
            // `clients.remove`，而阻塞式存储（SMB）上的 runBlocking 可能很久不返回 ——
            // 8 个槽位被 8 个僵尸线程占住，新浏览器一律被拒。
            session.clients.remove(socket)
            job.cancel()
            runCatching { socket.close() }
            runCatching { reader?.close() }
        }
    }
    private class Share(val socket: ServerSocket, val root: VfsUri, val token: String) {
        @Volatile var active = true
        /** 最近一次 accept 失败的原因（只有异常类名，不含路径或令牌）；null = 一直正常。 */
        @Volatile var failure: String? = null
        val address: InetAddress = socket.inetAddress
        val clients = ConcurrentHashMap<Socket, Client>()
        val rejected = AtomicInteger()
        val timer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "panelfm-remote-timeouts").apply { isDaemon = true }
        }
    }
    @Volatile private var share: Share? = null
    @Volatile private var currentUrl = ""
    val running: Boolean get() = share?.active == true
    val url: String get() = currentUrl
    val servedRoot: VfsUri? get() = share?.root

    /** 分享被 accept 连续失败停掉时的原因；null = 正常。UI 用它解释「为什么链接打不开了」。 */
    val failureReason: String? get() = share?.failure

    /**
     * 运行中但绑定地址已不是设备当前地址（换 Wi-Fi / DHCP 换 IP / 关掉热点）。
     *
     * 旧实现只显示「运行中 + 一条链接」，用户浏览器却 connection refused；`start()` 里的重绑定
     * 只在用户再点一次启动时生效，所以这里要给 UI 一个明确的失效信号。
     */
    val networkChanged: Boolean
        get() {
            val s = share ?: return false
            val alive = runCatching { bindAddress() }.getOrNull() ?: return false
            return alive != s.address
        }

    @Synchronized
    fun start(root: VfsUri): String? {
        // 因 accept 连续失败而停止的残留分享（share 仍留着好让 UI 读到 failureReason）：
        // 先收回它的 timer 与客户端，再重新绑定。否则 `running == false` 会让下面的
        // `if (running)` 整块跳过，旧 Share 的看门狗线程就永远留着（每次重启漏一个线程）。
        share?.let { session -> if (!session.active) stop() }
        // 绑定地址要跟随网络变化（审计 🟡7）：`bindAddress()` 只在 start() 求值一次，
        // 网络切换后旧 socket 仍绑在失效地址上，旧实现遇到 running 就直接返回旧 URL，
        // 浏览器永远连不上。地址变了就重新绑定。
        if (running) {
            val alive = runCatching { bindAddress() }.getOrNull()
            if (alive != null && alive == share?.address) return currentUrl
            stop()
        }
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
        var consecutiveFailures = 0
        while (session.active) {
            val socket = try {
                session.socket.accept()
            } catch (_: SocketTimeoutException) {
                // soTimeout 到点：正常轮询，回到 while 条件重新看 active。
                continue
            } catch (failure: Exception) {
                // 主动 stop() 会先置 active=false 再关监听 socket，此时 accept 抛出的
                // SocketException / ClosedChannelException 都是预期退出。
                // **不能**把「其它 SocketException」也当成主动停止：JDK 与 Android libcore 把
                // EMFILE/ENFILE 映射成 SocketException，旧实现直接 break 就是「分享静默死亡」——
                // running 仍为 true、failureReason 为 null、旧 URL 永远打不开，点「启动」也因地址未变
                // 直接返回旧链接。分类规则抽成 acceptFailurePolicy()（有单测）。
                consecutiveFailures++
                when (
                    acceptFailurePolicy(
                        stopRequested = !session.active,
                        consecutiveFailures = consecutiveFailures,
                        maxFailures = MAX_ACCEPT_FAILURES,
                    )
                ) {
                    AcceptFailurePolicy.STOPPED -> break
                    AcceptFailurePolicy.RETRY -> {
                        session.failure = "网络服务异常（${failure.javaClass.simpleName}）"
                        if (consecutiveFailures == 1 || consecutiveFailures % 50 == 0) {
                            Logx.w("RemoteHttp", "accept failed ${failure.javaClass.simpleName} x$consecutiveFailures")
                        }
                        runCatching { Thread.sleep(ACCEPT_BACKOFF_MS) }
                        continue
                    }
                    AcceptFailurePolicy.GIVE_UP -> {
                        Logx.w("RemoteHttp", "accept kept failing; stopping share")
                        // 连同 timer 与在途客户端一起收回：只置 active=false 会让
                        // panelfm-remote-timeouts 守护线程一直活着，而 start() 因 running==false
                        // 不会再 stop()，每次失败都漏一个线程。
                        session.failure = "网络服务异常（${failure.javaClass.simpleName}），连续 $consecutiveFailures 次"
                        session.active = false
                        runCatching { session.socket.close() }
                        session.clients.values.forEach { it.revoke() }
                        runCatching { session.timer.shutdownNow() }
                        break
                    }
                }
            }
            // 成功接下一次：连续失败计数与「最近一次失败」都清掉，
            // 瞬时故障恢复后不该继续在 UI 上挂着红字。
            consecutiveFailures = 0
            session.failure = null
            val client = Client(socket, session)
            var rejected = false
            synchronized(this) {
                if (share !== session || !session.active) {
                    runCatching { socket.close() }
                } else if (session.clients.size >= MAX_CLIENTS) {
                    rejected = true
                    val count = session.rejected.incrementAndGet()
                    if (count == 1 || count % 50 == 0) {
                        Logx.w("RemoteHttp", "client limit reached ($MAX_CLIENTS); rejected $count")
                    }
                } else {
                    session.clients[socket] = client
                }
            }
            if (socket.isClosed) continue
            if (rejected) {
                // 超上限先尽力回一个 503 短响应再关：旧实现直接 close，
                // 浏览器只看到「连接被重置」，分不清是服务没开还是并发满了。
                respondBusy(socket)
                continue
            }
            Thread({
                try {
                    socket.soTimeout = 10_000
                    handle(session, client)
                } catch (_: Exception) {
                    // Malformed, cancelled and timed-out clients have no user-visible side effects.
                } finally {
                    // revoke() 自己会释放槽位，这里只做清理。
                    client.revoke()
                }
            }, "panelfm-remote-conn").apply { isDaemon = true; start() }
        }
    }

    /** 并发超限时的兜底响应：短、不碰 VFS、不返回任何路径信息。 */
    private fun respondBusy(socket: Socket) {
        runCatching {
            val body = "共享连接数已满，请稍后重试。".toByteArray()
            val head = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\nRetry-After: 2\r\nCache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            socket.getOutputStream().run {
                write(head.toByteArray())
                write(body)
                flush()
            }
            runCatching { socket.shutdownOutput() }
        }
        runCatching { socket.close() }
    }

    /** 当前已占用的并发槽位数（诊断 / 单测用）。 */
    internal val activeClientCount: Int get() = share?.clients?.size ?: 0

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
                withTimeoutOrNull(STORAGE_TIMEOUT_MS) {
                    checkBoundary(session, vfs, target)
                    vfs.stat(target)
                }
            } ?: run {
                // 语义（别写错）：20 秒是**观察窗口**，不是中断手段。runBlocking 里的
                // stat/list/openRead 是阻塞调用、没有挂起点，取消只能在它返回之后生效
                //（同仓 MainActivity.persistTabsOnStop 记录了同一个坑）。
                // 真正兜底的是 session.timer 的 30 秒停滞看门狗：它 revoke() 关 socket/reader
                // 并立刻释放槽位；这里的超时只负责「能及时返回的实现按 503 响应」。
                if (!session.active) return
                respondRemoteError(out, session, path, 503, "共享暂不可用", "共享存储 20 秒内没有响应，请稍后重试。")
                return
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
                runBlocking(client.job) { withTimeoutOrNull(STORAGE_TIMEOUT_MS) { vfs.list(target) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!session.active) return
                respondRemoteError(out, session, path, 500, "读取目录失败", "存储返回了错误，请稍后重试。")
                return
            }
            if (items == null) {
                if (!session.active) return
                respondRemoteError(out, session, path, 503, "共享暂不可用", "共享存储 20 秒内没有响应，请稍后重试。")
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
            // 迟到的 reader 必须有人关：withTimeoutOrNull 不能中断阻塞式 openRead，
            // 超时返回 null 时 openRead 往往已经成功并返回了一个 reader（挂在已取消的协程上）。
            // 旧实现直接丢掉它 —— 每个超时请求泄漏一个 FD。
            val opened = java.util.concurrent.atomic.AtomicReference<VfsReader?>()
            val reader = try {
                runBlocking(client.job) {
                    withTimeoutOrNull(STORAGE_TIMEOUT_MS) {
                        checkBoundary(session, vfs, target)
                        vfs.openRead(target).also { opened.set(it) }
                    }
                }
            } catch (cancelled: CancellationException) {
                opened.getAndSet(null)?.let { runCatching { it.close() } }
                throw cancelled
            } catch (_: Exception) {
                opened.getAndSet(null)?.let { runCatching { it.close() } }
                if (!session.active) return
                respondRemoteError(out, session, path, 500, "无法读取文件", "存储返回了错误，请稍后重试。")
                return
            }
            if (reader == null) {
                opened.getAndSet(null)?.let { runCatching { it.close() } }
                if (!session.active) return
                respondRemoteError(out, session, path, 503, "共享暂不可用", "共享存储 20 秒内没有响应，请稍后重试。")
                return
            }
            opened.set(null)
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
                    // 同 stat：这里的超时不能中断阻塞读，只能让本线程不再无限等待；
                    // 响应头已经发出去了，卡住时按连接失败处理（内容可能被截断），
                    // 卡死的那次读由看门狗 revoke()（socket + reader）收回。
                    val n = runBlocking(client.job) {
                        withTimeoutOrNull(STORAGE_TIMEOUT_MS) { reader.read(buffer, 0, buffer.size) }
                    } ?: throw IOException("Storage read timed out")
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
        /**
         * 单次存储调用的**观察窗口**。它不能中断阻塞式 IO（见 handle() 里的说明）：
         * 能及时返回的实现超过这个时间就按 503 响应；真的卡死由 30 秒停滞看门狗收回槽位与 reader。
         */
        const val STORAGE_TIMEOUT_MS = 20_000L
        /** accept 连续失败多少次后停掉分享（同时收回 timer、写 failureReason 交给 UI 提示重启）。 */
        const val MAX_ACCEPT_FAILURES = 5
        const val ACCEPT_BACKOFF_MS = 200L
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

/**
 * accept 抛异常后的处置方式。
 *
 * 这条分类规则正是「分享静默死亡」的根因所在：JDK 与 Android libcore 会把 EMFILE/ENFILE
 * 这类资源耗尽映射成 [java.net.SocketException]，和「主动 stop() 关掉监听 socket」抛的是同一个类型。
 * 只看类型就 break，会让分享停在 `active` 仍为 true、`failureReason` 为 null 的状态，
 * 链接永久打不开且点「启动」也救不回来。
 */
internal enum class AcceptFailurePolicy {
    /** 主动 stop()：退出 accept 循环，不算失败，也不写 failure。 */
    STOPPED,

    /** 单次失败：记原因 + 200ms 退避后重试（不能让循环无延迟空转占满一核）。 */
    RETRY,

    /** 连续失败到上限：停掉分享、收回 timer 与在途客户端，并把原因暴露给 UI。 */
    GIVE_UP,
}

internal fun acceptFailurePolicy(
    stopRequested: Boolean,
    consecutiveFailures: Int,
    maxFailures: Int,
): AcceptFailurePolicy = when {
    stopRequested -> AcceptFailurePolicy.STOPPED
    consecutiveFailures >= maxFailures -> AcceptFailurePolicy.GIVE_UP
    else -> AcceptFailurePolicy.RETRY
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
