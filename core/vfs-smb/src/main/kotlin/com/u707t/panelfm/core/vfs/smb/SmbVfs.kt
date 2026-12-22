package com.u707t.panelfm.core.vfs.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskEntry
import com.hierynomus.smbj.share.DiskShare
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    /**
     * 只保护「懒连接 + 共享首开」两件事（第 5 批 🟡6）。
     *
     * 旧实现让所有入口都整段持锁（包括一次删几千项的递归删除），于是一个大目录删除期间
     * 列目录 / 播放 / 上传全部排队；而 SMB2 本身是**多路复用**协议（每个请求带 MessageId，
     * 响应按 id 配对），并发请求不需要应用层串行。
     */
    private val mutex = Mutex()

    /** 当前连接三件套 + 「关闭后不再发布」的守卫（第 5 批 🔵2）。 */
    private val connectionSlot = SmbConnectionSlot<SmbHandles>(
        open = { openHandles() },
        healthy = { it.connection.isConnected },
        close = { closeHandles(it) },
    )

    /**
     * 共享缓存：值里带**所属连接**（代际），丢弃连接时只清理那一代的项。
     *
     * 第 5 批复核 R3：旧实现 `dropConnection()` 在锁外 `clear()` 整张表再 close 全部共享，
     * 既可能关掉别的线程正在用的 `DiskShare`（对方马上拿到 "has already been closed"），
     * 也可能把「刚在新连接上开好的共享」一起清掉。用 owner（连接对象身份）做代际比较：
     * 取到不属于当前连接的对象就当缓存未命中，重开一次。
     */
    private val shareCache = java.util.concurrent.ConcurrentHashMap<String, SmbCachedShare<DiskShare>>()

    override suspend fun connect() {
        _state.value = VfsState.Connecting
        try {
            // 与其余入口共用 mutex：并发首开（双窗格 / 重连兜底）只建一次连接——
            // 旧实现无锁会双连并覆盖 client/connection/session（泄漏一个连接）
            mutex.withLock { withContext(env.dispatchers.vfs) { ensureConnected() } }
            _state.value = VfsState.Ready
        } catch (e: Exception) {
            val msg = (e as? VfsException)?.userMessage ?: (e.message ?: "连接失败")
            _state.value = VfsState.Error(msg)
            throw if (e is VfsException) e else mapError(e, "连接失败")
        }
    }

    // ------------------------------------------------------------------ 连接生命周期

    /** 建一条新连接（不做任何缓存判断；失败已归一成 [VfsException]）。 */
    private fun openHandles(): SmbHandles {
        val smbConfig = smbBuildConfig(cfg)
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
        Logx.i("SmbVfs", "connected ${cfg.user}@${cfg.host}:${cfg.port} (domain=${cfg.domain})")
        return SmbHandles(c, conn, sess)
    }

    private fun closeHandles(handles: SmbHandles) {
        runCatching { handles.session.close() }
        runCatching { handles.connection.close() }
        runCatching { handles.client.close() }
    }

    /**
     * 取当前可用的连接；旧连接上的共享必须真正关掉。
     *
     * 否则重连后那份 DiskShare 既不在 map 里（close() 遍历不到），也没人再引用它
     * —— 每次重连泄漏一个共享句柄。
     */
    private fun ensureConnected(): SmbHandles {
        val before = connectionSlot.current()
        val handles = connectionSlot.obtain()
        // 只回收上一代的共享：新连接刚开出来的项不能被误伤
        if (before != null && before !== handles) evictShares(keeping = handles)
        return handles
    }

    /**
     * 丢弃连接（会话 / 共享已失效）：清共享表 + 关会话 + 清三件套，下一次操作自动重连。
     *
     * 第 5 批 🟡4：旧实现只把状态码归成 `ProtocolError`，连接对象还留着（TCP 仍然
     * `isConnected`），于是永远不会重连 —— 会话过期后每个操作都失败到进程重启。
     */
    private fun dropConnection() {
        val dropped = connectionSlot.current()
        connectionSlot.drop()
        evictShares(only = dropped)
    }

    /**
     * 逐项清理共享缓存（逐项 `remove(key, value)`，不清整张表）。
     *
     * @param keeping 保留属于这条连接的项（重连后回收上一代时用）
     * @param only 只清理属于这条连接的项（丢弃连接时用）
     */
    private fun evictShares(keeping: SmbHandles? = null, only: SmbHandles? = null) {
        for (key in shareKeysToEvict(shareCache, keep = keeping, only = only)) {
            val entry = shareCache[key] ?: continue
            if (shareCache.remove(key, entry)) runCatching { entry.share.close() }
        }
    }

    /**
     * 打开（或复用）共享。
     *
     * `putIfAbsent` 让「检查 + 打开 + 落表」对同一个共享名只剩一个赢家：并发首开不会出现
     * 后写覆盖前写、多出来的 [DiskShare] 永不 close。
     *
     * 不再用 `computeIfAbsent`：映射函数里遇到失效状态要 `dropConnection()`（会改整张表），
     * 在 `computeIfAbsent` 内部改同一张 ConcurrentHashMap 属未定义行为。
     *
     * 第 5 批复核 R3：取到「不属于当前连接」的缓存项当作未命中（摘掉旧的、在新连接上重开），
     * 绝不把上一代会话的 [DiskShare] 交出去。
     */
    private fun shareOf(shareName: String): DiskShare {
        val handles = connectionSlot.current()
            ?: throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SMB 会话已关闭")
        shareCache[shareName]?.let { cached ->
            if (cached.owner === handles) return cached.share
            // 旧一代：先摘掉再关，避免把已死会话的对象交出去
            if (shareCache.remove(shareName, cached)) runCatching { cached.share.close() }
        }
        val sess = handles.session
        val opened = try {
            sess.connectShare(shareName) as? DiskShare
                ?: throw VfsException.ProtocolError("不是磁盘共享：$shareName")
        } catch (e: Exception) {
            throw mapError(e, "打开共享失败：$shareName")
        }
        val fresh = SmbCachedShare(handles, opened)
        val existing = shareCache.putIfAbsent(shareName, fresh)
        if (existing != null && existing.owner === handles) {
            runCatching { opened.close() }
            return existing.share
        }
        if (existing != null) {
            // 表里是更旧的一代：替换掉（关旧对象），用自己这份
            shareCache[shareName] = fresh
            runCatching { existing.share.close() }
        }
        return opened
    }

    /** `/share/a/b` → (share, "a\\b")；根路径且无默认共享时抛出引导文案（见 [NO_SHARE_MESSAGE]）。 */
    private fun split(uri: VfsUri): Pair<String, String> =
        splitSmbPath(uri.path, cfg.defaultShare) ?: throw VfsException.ProtocolError(NO_SHARE_MESSAGE)

    /** 懒连接 + 共享首开（持 [mutex]）→ 目标共享与相对路径。 */
    private suspend fun shareTarget(uri: VfsUri): SmbTarget = mutex.withLock {
        val (shareName, rel) = split(uri)
        ensureConnected()
        SmbTarget(shareName, shareOf(shareName), rel)
    }

    /** 只按共享名取共享（list / stat 自己解析路径，根目录要给引导文案）。 */
    private suspend fun shareByName(shareName: String): DiskShare = mutex.withLock {
        ensureConnected()
        shareOf(shareName)
    }

    /** 管理共享（`C$` / `ADMIN$`）默认只读护栏（第 5 批 🔵9）。 */
    private fun requireMutableShare(shareName: String, uri: VfsUri?) {
        if (!isSmbAdminShare(shareName)) return
        // 第 5 批复核 R8：给 `D$` 这类纯数据盘留出口（连接选项 smbAllowAdminWrite=true）
        if (cfg.allowAdminWrite) return
        throw VfsException.Permission(
            "管理共享 $shareName 默认只读：为避免误删系统盘，请改用单独创建的共享（如 public / media）" +
                "，或在连接编辑页的 SMB 设置里打开「允许写入管理共享」" +
                "（等效连接选项 ${SmbConfig.OPT_ALLOW_ADMIN_WRITE}=true）" +
                (uri?.let { "（${it.displayPath}）" } ?: ""),
        )
    }

    // ------------------------------------------------------------------ 列表

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> {
        // 根路径 + 未配置共享名：给出可执行引导。旧实现 `split()` 先抛，「或用 /共享名 进入」
        // 的文案是死代码，用户只会拿到一句「协议错误」
        val (shareName, rel) = splitSmbPath(uri.path, cfg.defaultShare)
            ?: throw VfsException.Unsupported(NO_SHARE_MESSAGE)
        val share = shareByName(shareName)
        return withContext(env.dispatchers.vfs) {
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

    private fun toMeta(parent: VfsUri, info: FileIdBothDirectoryInformation): FileMetadata =
        smbFileMetadata(parent.child(info.fileName), info.fileName, smbChildOf(info))

    // ------------------------------------------------------------------ 元数据

    override suspend fun stat(uri: VfsUri): FileMetadata {
        // 根 + 未配置共享名：返回目录快照（导航可停靠）；进入它时由 list() 给「填写共享名」引导
        val (shareName, rel) = splitSmbPath(uri.path, cfg.defaultShare) ?: return FileMetadata.dir(uri, "/")
        val share = shareByName(shareName)
        if (rel.isEmpty()) return FileMetadata.dir(uri, shareName)
        return withContext(env.dispatchers.vfs) {
            // 第 5 批 🔴1：属性位必须来自**条目本身**。`getFileInformation(path)` 按路径打开会
            // 跟随链接，返回的是链接**目标**的属性 —— 一个 junction 在 UI/计划器看来就成了普通目录。
            // 第 5 批复核 R5：主路径改成 `probeEntry`（1 次打开 + 1 次 QUERY_INFO），不再为每次 stat
            // 把父目录整列一遍（5000 项目录上是 5000 条元数据的代价）；列表只作兜底。
            val own = probeEntry(share, rel) ?: smbChildEntry(share, rel)
            if (own != null) return@withContext smbFileMetadata(uri, uri.name, own)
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

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) {
        val target = shareTarget(uri)
        requireMutableShare(target.shareName, uri)
        if (target.rel.isEmpty()) return
        withContext(env.dispatchers.vfs) {
            val share = target.share
            if (parents) {
                createSmbParentsChecked(
                    path = target.rel,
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
                    share.mkdir(target.rel)
                } catch (e: Exception) {
                    throw mapError(e, "创建目录失败", uri)
                }
            }
        }
    }

    override suspend fun touch(uri: VfsUri) {
        val target = shareTarget(uri)
        requireMutableShare(target.shareName, uri)
        withContext(env.dispatchers.vfs) {
            try {
                target.share.openFile(
                    target.rel, EnumSet.of(AccessMask.GENERIC_WRITE), null, SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
                ).use { }
            } catch (e: Exception) { throw mapError(e, "创建文件失败", uri) }
        }
    }

    /**
     * MT「保留文件时间」：SMB2 SET_INFO（FileBasicInformation.LastWriteTime）。
     *
     * 第 5 批 🔵7：SMBJ 的 [FileBasicInformation] 只有 4 个时间字段能 `DONT_SET`，
     * **属性字段没有 DONT_SET**（编码时 `getFileAttributes()` 原样写进 FILE_BASIC_INFORMATION，
     * 已按 smbj 0.13.0 的 `FileInformationFactory$5.write` 逐条核对）。旧实现固定传 `0L`，
     * 等于把 READONLY / HIDDEN / SYSTEM 全部清掉 —— 用户只想改 mtime，属性却被抹了。
     * 这里先按 handle 读一次当前属性，再原样回写。
     */
    override suspend fun setModified(uri: VfsUri, epochMillis: Long) {
        val target = shareTarget(uri)
        requireMutableShare(target.shareName, uri)
        withContext(env.dispatchers.vfs) {
            val handle = try {
                openHandle(target.share, target.rel, write = true)
            } catch (e: Exception) {
                throw mapError(e, "设置修改时间失败", uri)
            }
            try {
                // 第 5 批复核 R6：探测失败**绝不能**带着 0L 继续写 —— 那等于把 READONLY/HIDDEN 清掉
                // （就是第 10 条那个 bug 的窄化残留）。读不到属性就整体放弃，只报一句可读原因；
                // 「保留文件时间」是锦上添花，调用方本来就用 runCatching 包着（TransferTask:1227）。
                val attributes = smbAttributesForSet(handle, uri)
                try {
                    handle.setFileInformation(
                        FileBasicInformation(
                            FileBasicInformation.DONT_SET,
                            FileBasicInformation.DONT_SET,
                            FileTime.ofEpochMillis(epochMillis),
                            FileBasicInformation.DONT_SET,
                            attributes,
                        ),
                    )
                } catch (e: Exception) {
                    throw mapError(e, "设置修改时间失败", uri)
                }
            } finally {
                runCatching { handle.close() }
            }
        }
    }

    /** 读当前属性位；读不到就放弃这次 SET_INFO（[smbModifiedAttributes] 负责抛可读错误）。 */
    private fun smbAttributesForSet(handle: DiskEntry, uri: VfsUri): Long =
        smbModifiedAttributes(
            probed = runCatching { handle.getFileInformation(FileBasicInformation::class.java).fileAttributes }
                .onFailure { Logx.w("SmbVfs", "读取属性失败，已放弃回写 mtime：${uri.path}：${it.message}") }
                .getOrNull(),
            path = uri.displayPath,
        )

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) {
        if (uris.isEmpty()) return
        // 子项级进度（第 5 批 🟡6）：整棵树有多少项要扫完才知道，按 ProgressCallback 契约用 total = -1，
        // 界面表现为「进行中」而不是「删一个大目录全程停在 0%」。
        var processed = 0L
        val report: () -> Unit = { onProgress?.onProgress(processed, -1L) }
        withContext(env.dispatchers.vfs) {
            // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批。
            deleteTolerant(uris, null) { u ->
                // mutex 只包住懒连接 + share 首开，批量删除本身不再整批持锁
                val target = shareTarget(u)
                requireMutableShare(target.shareName, u)
                if (target.rel.isEmpty()) throw VfsException.Permission("不能删除共享根目录")
                // 属性必须来自**条目自己**（FILE_OPEN_REPARSE_POINT 探测，列表只作兜底）：
                // 拿不到就直接跟着 folderExists 走，等于又把 junction 当普通目录递归（数据丢失）。
                val own = probeEntry(target.share, target.rel) ?: smbChildEntry(target.share, target.rel)
                val isLink = own != null && smbIsReparsePoint(own.attributes)
                val isDir = own?.let { smbIsDirAttributes(it.attributes) }
                    ?: runCatching { target.share.folderExists(target.rel) }.getOrDefault(false)
                val outcome = SmbDeleteOutcome()
                var deletionFailure: Throwable? = null
                try {
                    smbDeleteTreeNoFollow(
                        deleter = ShareTreeDeleter(target.share, u),
                        rel = target.rel,
                        isDirectory = isDir,
                        isReparsePoint = isLink,
                        outcome = outcome,
                        onProcessed = { processed++; report() },
                    )
                } catch (e: Throwable) {
                    deletionFailure = e
                } finally {
                    // 取消 / 中途失败也要让「已处理数量」可见
                    report()
                }
                // 第 5 批复核 R7：被跳过的链接会让父目录 rmdir 报 STATUS_DIRECTORY_NOT_EMPTY
                // **先**抛出，旧实现在这之后才检查 skippedLinks —— 那句「已跳过 N 个链接」永远是死代码，
                // 用户只看到「已存在同名项」。现在跳过数优先于 rmdir 失败（取消仍然原样透传）。
                if (smbDeleteSkipBeats(deletionFailure, outcome.skippedLinks.size)) {
                    Logx.w(
                        "SmbVfs",
                        "delete skipped ${outcome.skippedLinks.size} reparse point(s): ${outcome.skippedLinks}" +
                            (deletionFailure?.let { " (parent rmdir failed: ${it.message})" } ?: ""),
                    )
                    throw VfsException.Io(
                        smbSkippedReparseMessage(outcome.skippedLinks, deletionFailure?.let(::smbDeletionReason)),
                    )
                }
                deletionFailure?.let { throw it }
                Logx.d("SmbVfs", "deleted ${target.rel} (${outcome.deleted} entries)")
            }
        }
    }

    /** 真 share 上的递归删除能力（[smbDeleteTreeNoFollow] 的适配层）。 */
    private inner class ShareTreeDeleter(
        private val share: DiskShare,
        private val root: VfsUri,
    ) : SmbTreeDeleter {

        override fun children(rel: String): List<SmbDirChild> = try {
            share.list(rel).filter { isSmbChildName(it.fileName) }.map { smbChildOf(it) }
        } catch (e: Exception) {
            throw mapError(e, "删除目录失败：$rel", root)
        }

        override fun deletePlain(rel: String, isDirectory: Boolean) {
            try {
                if (isDirectory) share.rmdir(rel, false) else share.rm(rel)
            } catch (e: Exception) {
                throw mapError(e, if (isDirectory) "删除目录失败：$rel" else "删除文件失败：$rel", root)
            }
        }

        override fun deleteLinkItself(rel: String, isDirectory: Boolean): Boolean {
            // FILE_OPEN_REPARSE_POINT = 「打开重解析点本身，别解析它」：
            // 否则服务端会跟随 junction / 符号链接，deleteOnClose 删掉的是**链接目标**。
            val options = EnumSet.of(
                SMB2CreateOptions.FILE_OPEN_REPARSE_POINT,
                if (isDirectory) SMB2CreateOptions.FILE_DIRECTORY_FILE else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,
            )
            val entry = try {
                share.open(
                    rel,
                    EnumSet.of(AccessMask.DELETE),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    options,
                )
            } catch (e: com.hierynomus.mssmb2.SMBApiException) {
                // 服务端不认这个打开选项（旧 Samba / 某些网关）：不跟随就没法安全删除 → 跳过并计数
                if (smbReparseOpenRefused(e.status)) return false
                throw mapError(e, "删除链接失败：$rel", root)
            } catch (e: Exception) {
                throw mapError(e, "删除链接失败：$rel", root)
            }
            // 真正的删除发生在句柄关闭时：deleteOnClose() 只下 FILE_DISPOSITION，
            // 不 close 就等于「标记了却永不执行」（还漏一个句柄）。
            var failure: Throwable? = null
            try {
                entry.deleteOnClose()
            } catch (e: Throwable) {
                failure = e
            } finally {
                try {
                    entry.close()
                } catch (e: Throwable) {
                    if (failure == null) failure = e
                }
            }
            failure?.let { throw mapError(it, "删除链接失败：$rel", root) }
            return true
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean {
        val (shareFrom, relFrom) = split(from)
        val (shareTo, relTo) = split(to)
        if (shareFrom != shareTo) return false
        val share = shareByName(shareFrom)
        requireMutableShare(shareFrom, from)
        return withContext(env.dispatchers.vfs) {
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
        val (shareName, _) = split(uri)
        val share = shareByName(shareName)
        withContext(env.dispatchers.vfs) {
            val info = share.shareInformation
            SpaceInfo(total = info.totalSpace, free = info.freeSpace)
        }
    }.getOrNull()

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader = SmbReader(uri, offset)

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter = SmbWriter(uri, offset)

    override suspend fun openWriteStaged(uri: VfsUri, size: Long?, offset: Long, tempUri: VfsUri): VfsWriter {
        require(com.u707t.panelfm.core.vfs.isOwnedResumePart(uri, tempUri))
        return SmbWriter(uri, offset, tempUri)
    }

    override fun close() {
        // 第 5 批 🔵2：先关共享，再把连接槽置为「已关闭」。
        // 顺序反过来的话，close() 期间刚好开始的 ensureConnected() 会建出一条没人再关的连接。
        evictShares()
        connectionSlot.closeAll()
        _state.value = VfsState.Idle
    }

    // ------------------------------------------------------------------ 内部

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
     * 读「这一项自己」的属性（**不跟随重解析点**）。
     *
     * 走父目录列表：`getFileInformation(path)` 按路径打开会跟随链接，拿到的是链接**目标**
     * 的属性。目录列表里每一项的 `fileAttributes` 属于条目本身，正好是判断链接需要的口径。
     *
     * @return null = 列表里没有这一项（并发删除 / 父目录不可读）→ 调用方退回按路径探测
     */
    private fun smbChildEntry(share: DiskShare, rel: String): SmbDirChild? {
        val parent = rel.substringBeforeLast('\\', "")
        val name = rel.substringAfterLast('\\', rel)
        return runCatching {
            share.list(parent).firstOrNull { it.fileName == name }?.let { smbChildOf(it) }
        }.getOrNull()
    }

    /**
     * 用 `FILE_OPEN_REPARSE_POINT` 打开**条目本身**读属性（`FileAllInformation` 一次拿全）。
     *
     * 这是 `stat` 的主路径（第 5 批复核 R5）：只读 `FILE_READ_ATTRIBUTES` + 一次 QUERY_INFO，
     * 不必把父目录整列一遍（5000 项目录上旧做法要为每次 stat 拉 5000 条）。
     * 也是最准的链接判定——只有它不会跟随重解析点。
     *
     * @return null = 打开/查询失败（没权限 / 已不存在 / 服务端不认该选项）→ 调用方退回列表探测
     */
    private fun probeEntry(share: DiskShare, rel: String): SmbDirChild? = runCatching {
        val entry = share.open(
            rel,
            EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT),
        )
        entry.use {
            val info = it.getFileInformation(FileAllInformation::class.java)
            SmbDirChild(
                name = rel.substringAfterLast('\\', rel),
                attributes = info.basicInformation.fileAttributes,
                size = info.standardInformation.endOfFile,
                lastModified = runCatching { info.basicInformation.lastWriteTime.toEpochMillis() }.getOrDefault(-1L),
            )
        }
    }.getOrNull()

    /**
     * 原生 SMB 异常 → 统一异常。
     *
     * @param uri 出错的**具体路径**（有就一定要传）。[VfsException.NotFound] /
     *   [VfsException.Conflict] 的文案由 uri 生成：旧实现拿共享根伪造（`smb://host/`），
     *   名字部分是空的，用户只看到「文件不存在：」「已存在同名项：」后面什么都没有。
     *   `null` = 路径未知（连接 / 打开共享等认证阶段）。
     */
    private fun mapError(e: Throwable, prefix: String, uri: VfsUri? = null): VfsException {
        if (e is VfsException) return e
        if (e is com.hierynomus.mssmb2.SMBApiException) {
            val failure = smbStatusFailure(e.status, prefix, uri, unknownPathUri())
            // 第 5 批 🟡4：会话 / 共享已失效 → 丢弃连接（SMBJ 不会自愈，旧对象留着就永远不重连）
            if (smbSessionInvalidation(e.status)) {
                Logx.w("SmbVfs", "session invalidated (${e.status}), dropping connection: $prefix")
                dropConnection()
                _state.value = VfsState.Error(failure.userMessage.ifBlank { "SMB 会话已失效，请重试" })
            }
            return failure
        }
        // 第 5 批复核 R3：别的线程正好 drop 了这代连接时，smbj 会对我们手上的共享/句柄抛
        // "<x> has already been closed"。它不是协议错误，也不能直出英文：丢弃 + 报可重试断线，
        // 下一次操作自然会拿新连接（真失败会由新一轮请求给出）。
        if (smbStaleHandle(e)) {
            Logx.w("SmbVfs", "stale smbj handle (${e.message}), dropping connection: $prefix")
            dropConnection()
            return VfsException.Network(
                VfsException.Network.Kind.DISCONNECTED,
                "$prefix：连接已被重置，请重试",
            )
        }
        // 第 5 批复核 R1：soTimeout=0 之后半开连接不会自己报错，只能靠「传输层超时 / 断链」
        // 这一类失败来丢弃连接（与 R2 同一处判定）。
        if (smbTransportLost(e)) {
            Logx.w("SmbVfs", "transport lost (${e.javaClass.simpleName}: ${e.message}), dropping connection: $prefix")
            dropConnection()
        }
        return when (e) {
            is java.net.UnknownHostException -> VfsException.Network(VfsException.Network.Kind.DNS, "$prefix：域名解析失败")
            is java.net.ConnectException -> VfsException.Network(VfsException.Network.Kind.REFUSED, "$prefix：连接被拒绝")
            is java.net.SocketTimeoutException -> VfsException.Network(VfsException.Network.Kind.TIMEOUT, "$prefix：连接超时")
            is IOException -> VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$prefix：${e.message}", e)
            else -> VfsException.ProtocolError("$prefix：${e.message}", e)
        }
    }

    /** 路径未知时兜底用的共享根（仅用于让文案不为空）。 */
    private fun unknownPathUri(): VfsUri = VfsUri.of("smb", cfg.host, "/")

    // ------------------------------------------------------------------ 流错误口径

    /**
     * 流失败（读 / 写共用，第 5 批 🟡2 按 SFTP 的 `publishStreamFailure` 对齐命名）→ 会话 [VfsState.Error]。
     *
     * 只对网络类失败生效：认证 / 配额 / 锁定 / 不存在动的是单次操作，不该把整个会话标红。
     */
    private fun publishStreamFailure(failure: VfsException) {
        if (failure !is VfsException.Network) return
        _state.value = VfsState.Error(
            failure.message?.takeIf { it.isNotBlank() } ?: failure.userMessage,
        )
    }

    /** 读到 / 写到字节 → 从 Error 恢复 Ready（Idle / Connecting 保持不变）。 */
    private fun markStreamSuccess() {
        if (_state.value is VfsState.Error) _state.value = VfsState.Ready
    }

    /** 偏移读：独立 handle，可 seek（流媒体 / 断点续传） */
    private inner class SmbReader(private val uri: VfsUri, startOffset: Long) : VfsReader {

        private var pos: Long = startOffset

        /**
         * 句柄槽（第 5 批复核 R2）：失败必须能把句柄复位，下一次 read 重新打开。
         *
         * 旧实现把 `file` 直接留在 reader 里，`ensureOpen()` 因为 `file != null` 永远短路 ——
         * 一次网络抖动之后这个 reader 就永久坏了（视频续播 / 重试都不会自愈）。
         */
        private val stream = SmbStreamHandle(
            open = {
                val target = shareTarget(uri)
                val share = target.share
                val rel = target.rel
                withContext(env.dispatchers.vfs) {
                    val opened = openHandle(share, rel, write = false)
                    size = runCatching { share.getFileInformation(rel).standardInformation.endOfFile }.getOrNull()
                    opened
                }
            },
            close = { runCatching { it.close() } },
        )

        override var size: Long? = null
            private set

        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            pos = position.coerceAtLeast(0)
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = try {
                val handle = stream.get()
                withContext(env.dispatchers.vfs) {
                    // 第 5 批 🔵3：直接用 SMBJ 的偏移读重载（fileOffset, offset, length），
                    // 不再每读一次就 ByteArray(length) + arraycopy
                    handle.read(buffer, pos, offset, length)
                }
            } catch (e: Exception) {
                // 原始 IOException / NtStatus 不能直接抛给 UI：归一成中文文案并同步会话状态
                throw readFailure(e)
            }
            if (n > 0) {
                pos += n
                markStreamSuccess()
            }
            return n
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray {
            val bytes = try {
                withContext(env.dispatchers.vfs) {
                    val handle = stream.get()
                    val out = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = handle.read(out, position + read, read, length - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read == length) out else out.copyOf(read)
                }
            } catch (e: Exception) {
                throw readFailure(e)
            }
            if (bytes.isNotEmpty()) markStreamSuccess()
            return bytes
        }

        /**
         * 读异常归一 + 句柄复位 + 会话状态（认证 / 配额 / 锁定等已有语义原样保留）。
         *
         * 第 5 批复核 R2：`stream.release()` 是**必须**的——不复位的话 `ensureOpen` 会一直
         * 把坏句柄还回去；连接层面的失败（会话失效 / 超时 / 断链，见 R1）再顺手丢弃连接，
         * 让下一次读自动重连。
         */
        private fun readFailure(e: Throwable): VfsException {
            stream.release()
            if (smbStreamFailureDropsConnection(e)) {
                Logx.w("SmbVfs", "read failed (${e.javaClass.simpleName}: ${e.message}), dropping connection")
                dropConnection()
            }
            return smbReadFailure(e, uri, unknownPathUri()).also { publishStreamFailure(it) }
        }

        override fun close() {
            stream.release()
        }
    }

    /** 偏移写：先写 `.name.panelfm.part`，commit 时 rename */
    private inner class SmbWriter(
        private val target: VfsUri,
        private val startOffset: Long,
        private val staging: VfsUri? = null,
    ) : VfsWriter {

        private var written: Long = startOffset
        private var finished = false

        /**
         * 句柄槽（第 5 批复核 R2）：写失败必须复位，否则 `ensureOpen` 永远返回坏句柄。
         *
         * 截断位置用 [written]（已确认写成功的字节数）而不是 [startOffset]：
         * 失败后重开会把 part 截到「已确认」为止，不会把上一轮写好的数据抹掉。
         */
        private val stream = SmbStreamHandle(
            open = {
                val (shareName, partPath) = partRel
                requireMutableShare(shareName, target)
                val share = shareByName(shareName)
                withContext(env.dispatchers.vfs) {
                    val opened = openHandle(share, partPath, write = true, createIfMissing = true)
                    try {
                        // 清掉续传点之后的旧尾巴；startOffset 与 written 在首次打开时相同
                        opened.setLength(written)
                    } catch (e: Exception) {
                        runCatching { opened.close() }
                        throw e
                    }
                    opened
                }
            },
            close = { runCatching { it.close() } },
        )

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
            try {
                val handle = stream.get()
                withContext(env.dispatchers.vfs) {
                    // 第 5 批 🔵3：SMBJ 的偏移写重载直接吃调用方的 buffer[offset, offset+length)
                    handle.write(buffer, written, offset, length)
                }
            } catch (e: Exception) {
                // 第 5 批 🟡2：裸 ISS / NtStatus（`STATUS_DISK_FULL ...`）不能直出 UI
                throw writeFailure(e)
            }
            written += length
            markStreamSuccess()
        }

        /**
         * 写流异常归一 + 句柄复位 + 会话状态（与读侧同一套口径，文案前缀是「写入中断」）。
         *
         * 第 5 批复核 R2：句柄必须复位，否则一次抖动之后这个 writer 再也写不进去；
         * 连接层面的失败（会话失效 / 超时 / 断链，见 R1）顺手丢弃连接。
         */
        private fun writeFailure(e: Throwable): VfsException {
            stream.release()
            if (smbStreamFailureDropsConnection(e)) {
                Logx.w("SmbVfs", "write failed (${e.javaClass.simpleName}: ${e.message}), dropping connection")
                dropConnection()
            }
            return smbWriteFailure(e, target, unknownPathUri()).also { publishStreamFailure(it) }
        }

        override suspend fun flush() = Unit

        override suspend fun commit() {
            if (finished) return
            // 0 字节写入也必须真实创建 part；失败不能变成「静默成功」。
            try {
                stream.get()
            } catch (e: Exception) {
                throw writeFailure(e)
            }
            finished = true
            // 先释放写句柄（关掉句柄才会 flush），再用 forRename 句柄做 rename
            stream.release()
            try {
                withContext(env.dispatchers.vfs) {
                    val (shareName, partPath) = partRel
                    val (_, targetPath) = split(target)
                    requireMutableShare(shareName, target)
                    // ensureOpen also creates empty uploads; commit requires DELETE access for rename.
                    val tmp = openHandle(shareByName(shareName), partPath, write = true, forRename = true)
                    tmp.use { it.rename(targetPath, true) }
                }
                markStreamSuccess()
            } catch (e: Exception) {
                throw writeFailure(e)
            }
        }

        override suspend fun abort() {
            finished = true
            stream.release()
            val (shareName, partPath) = partRel
            // 管理共享只读护栏同样覆盖 abort：写入在 openWrite 就被拒时 part 并不存在，
            // 这里无条件 rm 会删掉共享里同名的既有文件（护栏旁路的写操作）。
            if (!cfg.allowAdminWrite && isSmbAdminShare(shareName)) return
            withContext(env.dispatchers.vfs) {
                runCatching { shareByName(shareName).rm(partPath) }
            }
        }

        override fun close() {
            stream.release()
        }
    }

    class Factory : VfsFactory {
        override val scheme: String get() = "smb"

        override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
            SmbVfs(SmbConfig.from(config, secret, env.timeoutMs), env)
    }
}

/** 一次连接的三件套（client / connection / session）。 */
internal class SmbHandles(
    val client: SMBClient,
    val connection: Connection,
    val session: Session,
)

/** 一个共享 + 相对路径（`shareOf` 之后的所有操作都用它）。 */
internal data class SmbTarget(val shareName: String, val share: DiskShare, val rel: String)

/**
 * 共享缓存项：`owner` 是它所属的那一代连接（[SmbHandles] 对象身份）。
 *
 * 第 5 批复核 R3：有了 owner 才能「只清理命中项」——丢弃某代连接时不会误伤
 * 另一代刚开好的共享，也不会把已死会话的对象当成缓存命中交出去。
 */
internal class SmbCachedShare<S : Any>(val owner: Any, val share: S)

/**
 * 计算本次要逐项移除的缓存 key（纯函数，便于单测「只 remove 命中项」）。
 *
 * @param keep 非空 = 保留属于这条连接的项（重连后回收上一代）
 * @param only 非空 = 只清理属于这条连接的项（丢弃连接时）
 */
internal fun <K> shareKeysToEvict(
    cache: Map<K, SmbCachedShare<*>>,
    keep: Any? = null,
    only: Any? = null,
): List<K> = cache.entries
    .filter { (_, entry) ->
        val ownedByKept = keep != null && entry.owner === keep
        val matchesOnly = only == null || entry.owner === only
        !ownedByKept && matchesOnly
    }
    .map { it.key }

/**
 * 连接槽：管一份「连接对象」的懒建 / 复用 / 丢弃 / 关闭（第 5 批 🟡4 + 🔵2）。
 *
 * 抽成泛型（不碰 smbj 具体类型）是为了能纯 JVM 单测：
 *  - `obtain()` → `drop()` → `obtain()` 必须真的重新 `open()`（失效后自动重连）；
 *  - `closeAll()` 之后 `open()` 出来的对象必须**立刻关掉**（否则 close() 与连接并发时留孤儿连接）。
 */
internal class SmbConnectionSlot<T : Any>(
    private val open: () -> T,
    private val healthy: (T) -> Boolean,
    private val close: (T) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var currentSlot: T? = null

    @Volatile
    var isClosed: Boolean = false
        private set

    /** `open()` 的真实调用次数（诊断 + 单测断言「确实重连了」）。 */
    @Volatile
    var openCount: Int = 0
        private set

    fun current(): T? = currentSlot

    /** 取可用连接；没有 / 不健康就新建。已关闭时抛 [VfsException.Network] 并关掉刚建好的那份。 */
    fun obtain(): T {
        currentSlot?.let { if (healthy(it)) return it }
        val fresh = open()
        openCount++
        synchronized(lock) {
            if (isClosed) {
                // close() 已经跑过：刚建好的连接绝不能「复活」成没人再关的孤儿连接
                runCatching { close(fresh) }
                throw VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "SMB 会话已关闭")
            }
            val existing = currentSlot
            if (existing != null && existing !== fresh) {
                // 另一并发首开已经发布了可用连接：丢掉自己这份，避免多出来的连接泄漏
                if (healthy(existing)) {
                    runCatching { close(fresh) }
                    return existing
                }
                runCatching { close(existing) }
            }
            currentSlot = fresh
            return fresh
        }
    }

    /** 丢弃当前连接（会话 / 共享失效）：关掉旧对象，下一次 [obtain] 重新连。 */
    fun drop() {
        val old = synchronized(lock) { currentSlot.also { currentSlot = null } }
        old?.let { runCatching { close(it) } }
    }

    /** 关闭并把槽置为「已关闭」：此后 [obtain] 一律失败，不再重建。 */
    fun closeAll() {
        val old = synchronized(lock) {
            isClosed = true
            currentSlot.also { currentSlot = null }
        }
        old?.let { runCatching { close(it) } }
    }
}

// ---------------------------------------------------------------------- 纯逻辑（纯 JVM 单测覆盖）

internal fun isSmbChildName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name

/**
 * 属性位里是否带「重解析点」—— SMB 的 junction / 符号链接 / mount point 都是它。
 *
 * 第 5 批 🔴1：`isSymlink` 从来不设，于是 `FileOperationPlanner` 的「跳过链接」对 SMB 完全失效，
 * 而 SMBJ 默认由**服务端**解析重解析点 —— 删/复制父目录时会动到链接目标里的真实数据。
 */
internal fun smbIsReparsePoint(attributes: Long): Boolean =
    (attributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value) != 0L

internal fun smbIsDirAttributes(attributes: Long): Boolean =
    (attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L

/** 目录列表里的一项：名字 + 属性位 + 大小 / 时间（都是条目**自己**的，不含链接目标）。 */
internal data class SmbDirChild(
    val name: String,
    val attributes: Long,
    val size: Long = -1L,
    val lastModified: Long = -1L,
)

internal fun smbChildOf(info: FileIdBothDirectoryInformation): SmbDirChild = SmbDirChild(
    name = info.fileName,
    attributes = info.fileAttributes,               // long 位掩码
    size = info.endOfFile,
    lastModified = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(-1L),
)

/**
 * 目录列表项 → [FileMetadata]（纯函数，便于单测「重解析点必须标成 isSymlink」）。
 *
 * 抽出来的原因：旧 `toMeta` 里的 `isSymlink` 从不设置，改一行没有任何测试能看见。
 */
internal fun smbFileMetadata(uri: VfsUri, name: String, child: SmbDirChild): FileMetadata {
    val isDir = smbIsDirAttributes(child.attributes)
    return FileMetadata(
        uri = uri,
        name = name,
        isDirectory = isDir,
        isSymlink = smbIsReparsePoint(child.attributes),
        size = if (isDir) -1L else child.size,
        lastModified = child.lastModified,
        mimeType = if (isDir) null else MimeTypes.of(name.substringAfterLast('.', "")),
    )
}

/**
 * 管理共享（`C$` / `D$` / `ADMIN$` / `IPC$`）：系统盘 / 系统目录的隐藏共享。
 *
 * 第 5 批 🔵9：这类共享一进去就是整个系统盘，`delete` / `rename` 没有任何护栏，
 * 误点一次「删除文件夹」就能拆掉服务器。这里的最小方案是**只读**：
 * 浏览 / 下载照常，写操作（mkdir / touch / setModified / delete / rename / 上传）明确拒绝。
 * 想真正管理，请用单独创建的共享 —— 打开写入需要 UI 侧新增显式开关（跨模块，见批次报告）。
 */
internal fun isSmbAdminShare(name: String): Boolean {
    val normalized = name.trim().uppercase()
    if (normalized == "ADMIN\$" || normalized == "IPC\$") return true
    // 单盘符共享：C$ / D$ / Z$
    return normalized.length == 2 && normalized[1] == '$' && normalized[0] in 'A'..'Z'
}

/** 递归删除需要的最小 SMB 能力（假 share 即可单测，不需要真服务器）。 */
internal interface SmbTreeDeleter {
    /** 目录子项（名字 + 属性位）。 */
    fun children(rel: String): List<SmbDirChild>

    /** 普通项（非重解析点）删除：目录 rmdir，文件 rm。 */
    fun deletePlain(rel: String, isDirectory: Boolean)

    /**
     * 只删链接本身（`FILE_OPEN_REPARSE_POINT` + `deleteOnClose()`），绝不进入链接目标。
     *
     * @return `false` = 服务端拒绝「不跟随重解析点」→ 调用方降级为「跳过并计数」
     */
    fun deleteLinkItself(rel: String, isDirectory: Boolean): Boolean
}

/** 一棵树的删除统计（供调用方汇报：删了多少项 / 跳过了哪些链接）。 */
internal class SmbDeleteOutcome {
    var deleted: Int = 0
        private set

    private val _skippedLinks = mutableListOf<String>()
    val skippedLinks: List<String> get() = _skippedLinks

    internal fun onDeleted() {
        deleted++
    }

    internal fun onSkipped(rel: String) {
        _skippedLinks += rel
    }
}

/**
 * 不跟随重解析点的递归删除（第 5 批 🔴1）。
 *
 * 语义与本地后端 `deleteTreeNoFollow` 对齐：链接只删链接本身；服务端不接受
 * `FILE_OPEN_REPARSE_POINT` 时**不猜**、不删目标，改为跳过并计数（由调用方汇报给用户）。
 *
 * 取消（第 5 批 🟡6）：入口、每个子项、最终 rmdir 之前都有 `ensureActive()`。语义不变：
 * 中断即「剩下没删」，已删的不回滚。
 *
 * @param onProcessed 每处理完一项（含跳过的链接）回调一次，供进度上报
 */
internal suspend fun smbDeleteTreeNoFollow(
    deleter: SmbTreeDeleter,
    rel: String,
    isDirectory: Boolean,
    isReparsePoint: Boolean,
    outcome: SmbDeleteOutcome,
    onProcessed: () -> Unit = {},
) {
    currentCoroutineContext().ensureActive()
    // 顶层本身就是链接：只删链接本身，绝不递归进目标
    if (isReparsePoint) {
        if (deleter.deleteLinkItself(rel, isDirectory)) {
            outcome.onDeleted()
        } else {
            outcome.onSkipped(rel)
        }
        onProcessed()
        return
    }
    if (!isDirectory) {
        deleter.deletePlain(rel, isDirectory = false)
        outcome.onDeleted()
        onProcessed()
        return
    }
    for (child in deleter.children(rel)) {
        if (!isSmbChildName(child.name)) continue
        currentCoroutineContext().ensureActive()
        val childRel = "$rel\\${child.name}"
        val childDir = smbIsDirAttributes(child.attributes)
        if (smbIsReparsePoint(child.attributes)) {
            // junction / 符号链接：**不递归**，只删链接本身（服务端拒绝该选项时跳过并计数）
            if (deleter.deleteLinkItself(childRel, childDir)) {
                outcome.onDeleted()
            } else {
                outcome.onSkipped(childRel)
            }
            onProcessed()
            continue
        }
        smbDeleteTreeNoFollow(deleter, childRel, childDir, isReparsePoint = false, outcome, onProcessed)
    }
    currentCoroutineContext().ensureActive()
    deleter.deletePlain(rel, isDirectory = true)
    outcome.onDeleted()
    onProcessed()
}

/** 跳过链接时的用户文案（数量必须出现，绝不静默）。 */
internal fun smbSkippedReparseMessage(skippedLinks: List<String>, deletionReason: String? = null): String {
    val shown = skippedLinks.take(3).joinToString("、")
    val more = if (skippedLinks.size > 3) " 等 ${skippedLinks.size} 个" else ""
    val tail = deletionReason?.takeIf { it.isNotBlank() }?.let { "；父目录未删掉：$it" } ?: ""
    return "已跳过 ${skippedLinks.size} 个链接（服务端不支持「只删链接不跟随」）：$shown$more$tail"
}

/**
 * 删除结束时该报哪件事（第 5 批复核 R7）。
 *
 * 被跳过的链接会让父目录 `rmdir` 报 `STATUS_DIRECTORY_NOT_EMPTY`，而这个异常**先**抛出：
 * 旧实现把「已跳过 N 个链接」写在它之后，等于死代码，用户只看到「已存在同名项」。
 * 规则：有跳过就以跳过为主（附带 rmdir 原因）；取消永远原样透传。
 */
internal fun smbDeleteSkipBeats(failure: Throwable?, skippedCount: Int): Boolean {
    if (skippedCount <= 0) return false
    if (failure is kotlinx.coroutines.CancellationException) return false
    return true
}

/** 删除失败原因的可读文本（[VfsException] 走 userMessage，其它退回 message）。 */
internal fun smbDeletionReason(failure: Throwable): String =
    (failure as? VfsException)?.userMessage ?: (failure.message ?: failure.javaClass.simpleName)

/**
 * `setModified` 要回写的属性位（第 5 批复核 R6）。
 *
 * 探测失败**必须放弃整次 SET_INFO**：`FILE_BASIC_INFORMATION` 的属性字段没有 DONT_SET，
 * 带 `0L` 继续写就是把 READONLY / HIDDEN / SYSTEM 清掉（第 10 条那个 bug 的窄化残留）。
 */
internal fun smbModifiedAttributes(probed: Long?, path: String): Long {
    probed?.let { return it }
    throw VfsException.Io("无法读取文件属性，已取消修改时间以避免清掉只读/隐藏标记：$path")
}

/**
 * 流失败（读 / 写）之后是否必须丢弃连接（第 5 批复核 R1 + R2）。
 *
 * `soTimeout = 0` 之后，半开连接（Wi-Fi 掉线 / NAT 超时，没有 RST）不会自己报错，
 * 请求级超时要空等满 30 秒、`isConnected` 还一直是 true —— 只有「传输层超时 / 断链 /
 * 会话失效」这几类失败能把连接丢掉重来。句柄复位是**无条件**的，不在这里判断。
 */
internal fun smbStreamFailureDropsConnection(e: Throwable): Boolean {
    if (e is kotlinx.coroutines.CancellationException) return false
    if (e is VfsException) {
        val network = e as? VfsException.Network ?: return false
        return network.kind == VfsException.Network.Kind.DISCONNECTED ||
            network.kind == VfsException.Network.Kind.TIMEOUT ||
            network.kind == VfsException.Network.Kind.UNREACHABLE ||
            network.kind == VfsException.Network.Kind.REFUSED
    }
    val status = (e as? com.hierynomus.mssmb2.SMBApiException)?.status
    if (status != null) return smbSessionInvalidation(status)
    return smbTransportLost(e) || smbStaleHandle(e)
}

/**
 * 传输层断裂判据（第 5 批复核 R1）：超时 / 连接被重置 / socket 已关 / 对端没了。
 *
 * smbj 把这类错误分散在 `java.util.concurrent.TimeoutException`（请求超时）、
 * `IOException` 家族（socket 层）和几条 `SMBRuntimeException("... closed")` 文案里，
 * 所以既要看类型也要看文案。
 */
internal fun smbTransportLost(e: Throwable): Boolean {
    if (e is kotlinx.coroutines.CancellationException) return false
    if (e is java.util.concurrent.TimeoutException) return true
    if (e is java.io.InterruptedIOException) return true        // 含 SocketTimeoutException
    if (e is java.net.SocketException) return true              // 含 ConnectException / Connection reset
    if (e is java.io.EOFException) return true
    if (e is java.net.UnknownHostException) return true
    if (e is com.hierynomus.protocol.transport.TransportException) return true
    if (e is com.hierynomus.smbj.common.SMBRuntimeException && smbStaleHandle(e)) return true
    val detail = e.message?.lowercase() ?: return false
    return SM_TRANSPORT_FAILURE_HINTS.any { detail.contains(it) }
}

/**
 * 「句柄 / 共享 / 会话已经被关掉」的 smbj 文案（第 5 批复核 R3）。
 *
 * `Open` / `Share` 在被 close 之后会抛 `SMBRuntimeException("<x> has already been closed")`。
 * 在本仓这是「别的线程刚丢弃了这一代连接」的正常竞态，不是协议错误，也不能直出英文。
 */
internal fun smbStaleHandle(e: Throwable): Boolean {
    if (e is VfsException) return false
    val detail = e.message?.lowercase() ?: return false
    return SM_STALE_HANDLE_HINTS.any { detail.contains(it) }
}

private val SM_STALE_HANDLE_HINTS = listOf(
    "has already been closed",
    "share has been closed",
    "connection is closed",
    "session is closed",
    "no connection",
)

private val SM_TRANSPORT_FAILURE_HINTS = listOf(
    "timed out",
    "timeout",
    "connection reset",
    "broken pipe",
    "socket closed",
    "socket not connected",
    "unexpected end of stream",
    "connection aborted",
)

/**
 * SMBJ 配置（第 5 批 🟡3）。
 *
 * **`soTimeout` 必须是 0**（= 不设 socket 读超时，也是 SMBJ 自己的默认值）：
 * 旧实现用 `cfg.timeoutMs`（30 秒）当空闲读超时，而 SMB2 没有心跳 —— 会话空闲 30 秒就
 * `SocketTimeoutException`，SMBJ 直接关连接并把在途请求全部 fail。后果：闲置后首次操作要重连、
 * **SMB 视频暂停 30 秒再续播直接报错**、长空闲会话反复重建。
 *
 * 请求级超时仍由 `withTimeout` 提供；空闲 / 半开连接交给「失效状态映射 + 重连」
 * （第 5 批 🟡4 的 `dropConnection`）。两条必须同批存在，否则半开连接会暴露成「永不失败的操作」。
 */
internal fun smbBuildConfig(cfg: SmbConfig): SmbjConfig =
    SmbjConfig.builder()
        .withDfsEnabled(false)                       // 关闭 DFS：避免 JNA 本地库依赖
        .withTimeout(cfg.timeoutMs, TimeUnit.MILLISECONDS)
        .withSoTimeout(0)
        // 第 5 批复核 R1：soTimeout=0 之后没有东西会主动发现「对端悄悄消失」的连接，
        // 用 SO_KEEPALIVE 让内核在空闲时探活（周期由系统决定，Android 上是分钟级）。
        // 它只是兜底：真正把僵尸连接丢掉的是请求级超时 + 失效状态映射（dropConnection）。
        .withSocketFactory(SmbKeepAliveSocketFactory())
        .build()

/**
 * SMB socket 工厂：打开 `SO_KEEPALIVE`（第 5 批复核 R1）。
 *
 * `soTimeout = 0` 之后没有任何东西会主动发现「对端悄悄消失」的连接；`SO_KEEPALIVE`
 * 让内核在连接空闲时探活，最终把半开连接判死 —— 这是 `dropConnection()` 之外唯一能
 * 在**没有请求**时把僵尸连接暴露出来的手段（探测周期由系统决定，Android 上是分钟级，
 * 所以它只是兜底，不能替代请求级超时 + 失效状态映射）。
 */
internal class SmbKeepAliveSocketFactory : javax.net.SocketFactory() {
    private fun keepAlive(socket: java.net.Socket): java.net.Socket = socket.apply {
        runCatching { keepAlive = true }
        runCatching { tcpNoDelay = true }
    }

    override fun createSocket(): java.net.Socket = keepAlive(java.net.Socket())

    override fun createSocket(host: String, port: Int): java.net.Socket =
        keepAlive(java.net.Socket(host, port))

    override fun createSocket(
        host: String,
        port: Int,
        localHost: java.net.InetAddress,
        localPort: Int,
    ): java.net.Socket = keepAlive(java.net.Socket(host, port, localHost, localPort))

    override fun createSocket(host: java.net.InetAddress, port: Int): java.net.Socket =
        keepAlive(java.net.Socket(host, port))

    override fun createSocket(
        address: java.net.InetAddress,
        port: Int,
        localAddress: java.net.InetAddress,
        localPort: Int,
    ): java.net.Socket = keepAlive(java.net.Socket(address, port, localAddress, localPort))
}

/**
 * 流句柄槽（第 5 批复核 R2）。
 *
 * 旧实现把 `file` 直接存在 reader / writer 里：`ensureOpen()` 看到 `file != null` 就短路，
 * 一次网络抖动之后那个 reader / writer 就永久坏掉（视频续播、重试上传都不会自愈）。
 * 这里把「懒打开 / 失败复位 / 重新打开」收敛成一处，`openCount` 供单测断言「确实重开了」。
 *
 * 约定：一条流只被一个消费者使用（与服务端句柄一致）；并发调用方看到的是「谁先到谁打开」。
 */
internal class SmbStreamHandle<T : Any>(
    private val open: suspend () -> T,
    private val close: (T) -> Unit,
) {
    private val lock = Any()

    @Volatile
    private var current: T? = null

    /** 成功打开的累计次数（诊断 + 单测断言「失败后确实重开了句柄」）。 */
    @Volatile
    var openCount: Int = 0
        private set

    fun current(): T? = current

    /** 取句柄；没有就打开。打开失败时保持为空（下一次 [get] 会再试）。 */
    suspend fun get(): T {
        current?.let { return it }
        val opened = open()
        synchronized(lock) {
            val existing = current
            if (existing != null && existing !== opened) {
                // 并发打开：保留先到的那份，自己这份关掉（避免句柄泄漏）
                runCatching { close(opened) }
                return existing
            }
            openCount++
            current = opened
            return opened
        }
    }

    /** 失败 / 结束时复位：关掉旧句柄并置空，下一次 [get] 重新打开。 */
    fun release() {
        val old = synchronized(lock) { current.also { current = null } }
        old?.let { runCatching { close(it) } }
    }
}

/**
 * SMB 的 NtStatus → 统一异常（纯逻辑，便于纯 JVM 单测；见 `SmbErrorMappingTest`）。
 *
 * @param uri 出错的**具体路径**。旧实现把所有 NotFound / Conflict 都伪造在共享根上，
 *   `VfsException.NotFound` 的文案就变成「文件不存在：/」，用户看不出是哪个文件。
 * @param fallback 路径未知（连接 / 打开共享等认证阶段）时的兜底 URI，避免文案为空。
 *
 * ACCESS_DENIED 分两种口径：已知路径 → 该文件 / 目录没权限（[VfsException.Permission]）；
 * 路径未知（认证阶段）→ [VfsException.Auth]。否则用户会被引去反复重输密码。
 *
 * 第 5 批 🟡5 补齐常见状态：
 *  - `SHARING_VIOLATION` / `FILE_LOCK_CONFLICT` → 「文件正被占用」（冲突语义，但**必须换文案**：
 *    `Conflict` 的固定文案是「已存在同名项」，会把「被占用」误导成「重名」，用户于是去改名）；
 *  - `DIRECTORY_NOT_EMPTY` → [VfsException.Conflict]；
 *  - `NOT_A_DIRECTORY` / `FILE_IS_A_DIRECTORY` → [VfsException.IllegalArgument]；
 *  - `NO_SUCH_FILE` → [VfsException.NotFound]（与两个 OBJECT_* 同档）。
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
    NtStatus.STATUS_NO_SUCH_FILE,
    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
    -> VfsException.NotFound(uri ?: fallback)
    NtStatus.STATUS_OBJECT_NAME_COLLISION -> VfsException.Conflict(uri ?: fallback)
    NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> VfsException.Conflict(uri ?: fallback)
    NtStatus.STATUS_SHARING_VIOLATION,
    NtStatus.STATUS_FILE_LOCK_CONFLICT,
    -> VfsException.Permission("文件正被占用：${(uri ?: fallback).displayPath}，请关闭占用它的程序或文件后重试")
    NtStatus.STATUS_NOT_A_DIRECTORY,
    NtStatus.STATUS_FILE_IS_A_DIRECTORY,
    -> VfsException.IllegalArgument("目标类型不符（不是目录 / 是目录）：${(uri ?: fallback).displayPath}（$prefix）")
    NtStatus.STATUS_DISK_FULL -> VfsException.Quota("共享空间不足")
    NtStatus.STATUS_NETWORK_NAME_DELETED,
    NtStatus.STATUS_USER_SESSION_DELETED,
    NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
    NtStatus.STATUS_FILE_CLOSED,
    -> VfsException.Network(VfsException.Network.Kind.DISCONNECTED, "$prefix：SMB 会话已失效，可重试")
    else -> VfsException.ProtocolError("$prefix：$status")
}

/**
 * 这些状态说明**会话 / 共享 / 句柄已经没了**（不是这次操作本身的问题）：必须丢掉连接重连。
 *
 * 第 5 批 🟡4：旧实现把它们全归 `ProtocolError`，连接判定又只看 TCP `isConnected`
 * （这些状态不会关 socket），于是会话过期后每个操作都失败、直到进程重启。
 */
internal fun smbSessionInvalidation(status: NtStatus): Boolean = when (status) {
    NtStatus.STATUS_NETWORK_NAME_DELETED,
    NtStatus.STATUS_USER_SESSION_DELETED,
    NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
    NtStatus.STATUS_FILE_CLOSED,
    -> true
    else -> false
}

/**
 * 服务端「不认识 / 不接受」`FILE_OPEN_REPARSE_POINT` 时的状态码。
 *
 * 命中就降级为「跳过并计数」：绝不能退回「跟随解析再删」——那正是会删掉链接目标数据的路径。
 */
internal fun smbReparseOpenRefused(status: NtStatus): Boolean = when (status) {
    NtStatus.STATUS_NOT_SUPPORTED,
    NtStatus.STATUS_NOT_IMPLEMENTED,
    NtStatus.STATUS_INVALID_PARAMETER,
    -> true
    else -> false
}

/**
 * 读流异常 → 统一口径（与 WebDAV `DavReader` 一致；S3 / SFTP / SMB / FTP 各有一份，改动请同步）。
 *
 * `TransferTask` 用 `(e as? VfsException)?.userMessage ?: e.message` 生成失败原因：
 * 旧实现把 `file.read(...)` 的原始 IOException / smbj 异常直接抛出去，用户看到的是
 * 「Connection reset」这类英文 socket 文案，顶部会话状态还停在「就绪」。
 *
 * 纯函数，无 Android 依赖 —— 可纯 JVM 单测（见 `SmbErrorMappingTest`）。
 */
internal fun smbReadFailure(e: Throwable, uri: VfsUri, fallback: VfsUri): VfsException =
    smbStreamFailure(e, uri, fallback, "读取中断")

/**
 * 写流异常 → 同一套口径（文案前缀换成「写入中断」；第 5 批 🟡2）。
 *
 * 旧实现 `write` / `ensureOpen` / `commit` 三处都没有 `mapError`：上传失败时
 * `STATUS_DISK_FULL ...` 这类英文原文直出 UI，而会话状态还写着「就绪」。
 */
internal fun smbWriteFailure(e: Throwable, uri: VfsUri, fallback: VfsUri): VfsException =
    smbStreamFailure(e, uri, fallback, "写入中断")

/** 读 / 写流异常的公共实现：取消透传、已有语义保留、超时归 TIMEOUT、其它 IO 归 UNREACHABLE。 */
private fun smbStreamFailure(e: Throwable, uri: VfsUri, fallback: VfsUri, action: String): VfsException {
    if (e is kotlinx.coroutines.CancellationException) throw e
    if (e is VfsException) return e
    // NtStatus 有明确语义（没权限 / 锁定 / 空间不足 / 不存在）：按协议口径，绝不归成网络错误
    if (e is com.hierynomus.mssmb2.SMBApiException) {
        return smbStatusFailure(e.status, action, uri, fallback)
    }
    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    if (e is java.net.SocketTimeoutException || detail.contains("timed out", ignoreCase = true)) {
        return VfsException.Network(VfsException.Network.Kind.TIMEOUT, "$action：$detail，可重试", e)
    }
    if (e is IOException) {
        return VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "$action：$detail，可重试", e)
    }
    return VfsException.ProtocolError("$action：$detail", e)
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
