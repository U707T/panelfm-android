package com.u707t.panelfm.core.vfs.s3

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
import com.u707t.panelfm.core.vfs.VirtualFileSystem
import com.u707t.panelfm.core.vfs.BulkProgressHandle
import com.u707t.panelfm.core.vfs.BulkProgressSink
import com.u707t.panelfm.core.vfs.deleteTolerant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * S3 兼容对象存储（自研 SigV4 客户端）。
 *
 * 路径模型：`s3://bucket/key/dir/file`；`s3://_/` = 列出所有 Bucket（一键选择）。
 *  - 列表：ListObjectsV2 + delimiter 模拟目录，continuation-token 分页
 *  - 读取：GET + Range（断点续传下载 / 媒体播放）
 *  - 写入：≤ partSize 单次 PUT；更大自动 Multipart（8 MB 分片，边传边分）
 *  - 复制/移动：服务端 CopyObject（同桶秒级）
 *  - 自动 Content-Type（按扩展名映射）、可选自定义下载域名
 */
class S3Vfs(
    private val cfg: S3Config,
    private val env: VfsEnv,
) : VirtualFileSystem {

    override val id: String = "s3:${cfg.endpoint}:${cfg.accessKey.take(6)}"
    override val scheme: String = "s3"
    override val label: String = cfg.endpoint.removePrefix("https://").removePrefix("http://")

    override val capabilities = VfsCapabilities(
        rename = true,              // CopyObject + Delete（服务端）
        serverSideCopy = true,
        rangeRead = true,
        rangeWrite = false,         // 上传不做偏移续写（Multipart 断点跨进程续传在 M9 落库）
        resumable = Resumability.NONE,
        permissions = false,
        space = false,
        symlinks = false,
        recursiveDelete = true,
        touch = true,
        streamingList = true,
        writable = true,
    )

    private val _state = MutableStateFlow<VfsState>(VfsState.Idle)
    override val state: StateFlow<VfsState> = _state

    private val client = S3Client(cfg)
    // 注：曾有一把覆盖全部操作的 Mutex（第 6 批移除）。S3 无会话状态、每个请求独立签名，
    // 该锁没有保护对象，还会把独立操作串行化（大目录删除期间另一个窗格的列表一起卡住）。

    /**
     * 批量复制 / 改名的进度接缝（[rename] / [serverSideCopy] 共用；默认 `null` = 不回调、零开销）。
     *
     * 为什么不用签名参数：`VirtualFileSystem.rename/serverSideCopy` 被所有后端共用，不能加
     * `onProgress`；所以进度只能走这个内部钩子。**本仓当前没有调用方** —— 它是留给 UI /
     * 传输层接线的接缝（设置后由 vfs dispatcher 串行回调，节流由设置方负责）。
     * 回调里抛的异常会被吞掉：进度问题不允许破坏复制本身。
     *
     * **多任务并存**：`VirtualFileSystem` 是会话级共享的，同一连接上可能同时有两个任务在跑
     * 服务端快路径，所以这里维护的是**汇的集合**，而不是单一槽位：注册返回撤销句柄，
     * 任务结束时只撤销自己那份（见 [BulkProgressHandle]）。
     */
    private val bulkSinks = java.util.concurrent.CopyOnWriteArraySet<BulkProgressSink>()

    override fun setBulkProgress(sink: BulkProgressSink): BulkProgressHandle? {
        bulkSinks.add(sink)
        return BulkProgressHandle { bulkSinks.remove(sink) }
    }

    /**
     * 当前这一轮复制的进度回调（没有汇时返回 `null`，零开销）。
     *
     * 返回的是**读时取快照**的包装：复制过程中别的任务注册 / 撤销都不会让本轮回调失效。
     */
    private fun bulkProgressCallback(): ((done: Int, total: Int) -> Unit)? {
        if (bulkSinks.isEmpty()) return null
        return { done, total ->
            bulkSinks.forEach { sink -> runCatching { sink.onProgress(done, total) } }
        }
    }

    override suspend fun connect() {
        _state.value = VfsState.Connecting
        try {
            withContext(env.dispatchers.vfs) {
                // 有默认 Bucket 时只验证该 Bucket（受限密钥可能没有 ListBuckets 权限，
                // 旧实现无条件 listBuckets 会让这类连接直接不可用）；
                // 没有默认 Bucket 才列出全部 Bucket（供一键选择）。
                val b = cfg.bucket
                if (b != null) client.listObjects(b, "", delimiter = "/", maxKeys = 1)
                else client.listBuckets()
            }
            _state.value = VfsState.Ready
        } catch (e: Exception) {
            val msg = (e as? VfsException)?.userMessage ?: (e.message ?: "连接失败")
            _state.value = VfsState.Error(msg)
            throw if (e is VfsException) e else VfsException.Network(VfsException.Network.Kind.UNREACHABLE, msg, e)
        }
    }

    /**
     * 从 URI 解析 Bucket 名。
     * 约定：`s3://bucket/key`；连接根用端点（host:port）或 `_` 作为 authority —— 这两者都**不是** Bucket 名，
     * 此时回落到配置的默认 Bucket（没有则返回 null = 列出全部 Bucket）。
     * （历史 bug：把 `host:port` 当成了 Bucket 名 → 列表请求 404 / 403，S3 完全不可用。）
     */
    private fun bucketOf(uri: VfsUri): String? {
        val a = uri.authority
        return a.takeIf { it.isNotBlank() && it != "_" && it != cfg.uriAuthority } ?: cfg.bucket
    }

    private fun keyOf(uri: VfsUri): String = uri.path.trim('/')

    // ------------------------------------------------------------------ 列表

    override suspend fun list(uri: VfsUri, options: ListOptions): List<FileMetadata> =
        withContext(env.dispatchers.vfs) {
            val bucket = bucketOf(uri)
            if (bucket == null) {
                // 根：列出所有 bucket（保留连接参数 ?c=，否则点进 Bucket 后找不到会话）
                val buckets = client.listBuckets()
                val items = buckets.map { name ->
                    FileMetadata.dir(VfsUri.of(scheme, name, "/", uri.query), name)
                }
                return@withContext sortFileItems(items, options.sort)
            }
            val prefix = keyOf(uri).let { if (it.isEmpty()) "" else "$it/" }
            val filter = options.filter
            val items = ArrayList<FileMetadata>()
            // >1000 条时按 continuation-token 翻页拉全（旧实现只看第一页，大目录会静默少一半）
            var token: String? = null
            var more = true
            while (more) {
                val page = client.listObjects(bucket = bucket, prefix = prefix, delimiter = "/", continuationToken = token)
                page.entries.forEach { entry ->
                    if (entry.isPrefix) {
                        val name = entry.key.removePrefix(prefix).trimEnd('/')
                        if (name.isNotEmpty()) items.add(FileMetadata.dir(uri.child(name), name))
                    } else {
                        if (entry.key == prefix) return@forEach  // 目录占位对象
                        val name = entry.key.removePrefix(prefix)
                        if (name.isEmpty() || name.contains('/')) return@forEach
                        if (!options.showHidden && name.startsWith(".")) return@forEach
                        if (!filter.isNullOrBlank() && !name.contains(filter, ignoreCase = true)) return@forEach
                        items.add(
                            FileMetadata(
                                uri = uri.child(name),
                                name = name,
                                isDirectory = false,
                                size = entry.size,
                                lastModified = entry.lastModified,
                                mimeType = MimeTypes.of(name.substringAfterLast('.', "")),
                                etag = entry.etag,
                            )
                        )
                    }
                }
                token = advancedToken(page, token)
                more = page.truncated && token != null
            }
            sortFileItems(items, options.sort)
        }

    override suspend fun stat(uri: VfsUri): FileMetadata {
        val bucket = bucketOf(uri) ?: return FileMetadata.dir(uri, uri.authority.ifEmpty { "/" })
        val key = keyOf(uri)
        return withContext(env.dispatchers.vfs) {
            if (key.isEmpty()) return@withContext FileMetadata.dir(uri, bucket)
            // 目录：以 "key/" 作为占位对象，或存在子对象
            val asDir = client.head(bucket, "$key/")
            if (asDir != null) return@withContext FileMetadata.dir(uri, uri.name, asDir.lastModified)
            val asFile = client.head(bucket, key)
            if (asFile != null) {
                return@withContext FileMetadata(
                    uri = uri,
                    name = uri.name,
                    isDirectory = false,
                    size = asFile.size,
                    lastModified = asFile.lastModified,
                    mimeType = MimeTypes.of(uri.name.substringAfterLast('.', "")),
                    etag = asFile.etag,
                )
            }
            // 有子对象 → 视作目录
            val children = client.listObjects(bucket, "$key/", delimiter = "/", maxKeys = 1)
            if (children.entries.isNotEmpty()) return@withContext FileMetadata.dir(uri, uri.name)
            throw VfsException.NotFound(uri)
        }
    }

    // ------------------------------------------------------------------ 写操作

    override suspend fun mkdir(uri: VfsUri, parents: Boolean) {
        val bucket = bucketOf(uri) ?: throw VfsException.Unsupported("请先选择 Bucket")
        val key = keyOf(uri)
        if (key.isEmpty()) return
        withContext(env.dispatchers.vfs) {
            client.putBytes(bucket, "$key/", ByteArray(0), "application/x-directory")
        }
    }

    override suspend fun touch(uri: VfsUri) {
        val bucket = bucketOf(uri) ?: throw VfsException.Unsupported("请先选择 Bucket")
        val key = keyOf(uri)
        withContext(env.dispatchers.vfs) { client.putBytes(bucket, key, ByteArray(0), contentTypeOf(uri.name), createOnly = true) }
    }

    override suspend fun delete(uris: List<VfsUri>, onProgress: ProgressCallback?) {
        // 桶根不是对象：key 为空时 `DELETE /<bucket>` 是 **DeleteBucket**，
        // 会连桶策略 / 生命周期 / 版本化 / tag 一起删掉（非空桶还回 409）。
        // 连接根把每个 Bucket 列成目录（见 list()），用户在这里点删除就走到这条路径 ——
        // 整批先校验，一个请求都不发，也避免被 deleteTolerant 折成「部分失败」。
        uris.firstOrNull { keyOf(it).isEmpty() }?.let { throw VfsException.Unsupported(BUCKET_ROOT_DELETE_MESSAGE) }
        // v2.7.6（审计 🟡5）：逐项继续，单项失败不中止整批。
        deleteTolerant(uris, onProgress) { u ->
            val bucket = bucketOf(u)
            if (bucket != null) {
                val key = keyOf(u)
                withContext(env.dispatchers.vfs) { deleteRecursive(bucket, key) }
            }
        }
    }

    /**
     * 删掉「本次已确认复制成功」的源对象。
     *
     * 为什么不再走 [deleteRecursive]（它重新枚举源前缀后把看到的一切都删掉）：`copyRecursive`
     * 的枚举与删除之间，另一个客户端完全可能往源前缀里写新对象 —— 重新枚举会把它一起删掉，
     * 于是用户既没在目标拿到它、源里也没了（静默数据丢失）。
     *
     * 现在只按复制成功清单分批 [S3Client.deleteObjects]：「复制成功」由每次 CopyObject 的
     * `200 + <CopyObjectResult>`（或 HEAD 复核）确认，「删除成功」由 DeleteObjects 的响应体
     * 确认（读取失败 / 出现 `<Error>` 一律抛，绝不静默成功）。
     *
     * 代价：复制期间新写入源前缀的对象会**留在源里**（安全方向：宁可多一份，绝不凭空消失）。
     */
    private suspend fun deleteCopiedSources(bucket: String, fromKey: String, copiedKeys: List<String>) {
        if (copiedKeys.isEmpty()) {
            // 什么都没复制就删源 = 纯数据丢失；宁可报错也不动源
            throw VfsException.ProtocolError(
                "没有复制任何对象，已保留源 s3://$bucket/${fromKey.trim('/')}，请重试",
            )
        }
        copiedKeys.chunked(1000).forEach { client.deleteObjects(bucket, it) }
        Logx.d("S3Vfs", "deleted ${copiedKeys.size} copied source objects s3://$bucket/$fromKey")
    }

    /**
     * 用户显式删除（`delete()`）走这里：**重新枚举前缀是正确语义**（删目录 = 删里面的一切）。
     * `rename()` 的删源阶段**不再**调用它，改走 [deleteCopiedSources]（只删已复制成功的清单），
     * 否则复制期间新写入的对象会被一起删掉。
     */
    private suspend fun deleteRecursive(bucket: String, key: String) {
        // 兜底：空 key 必须在这里被拦住（桶根删除 = DeleteBucket）。
        if (key.isEmpty()) throw VfsException.Unsupported(BUCKET_ROOT_DELETE_MESSAGE)
        val meta = client.head(bucket, key)
        val isDir = meta == null && key.isNotEmpty()
        if (isDir) {
            var token: String? = null
            do {
                val page = client.listObjects(bucket, "$key/", delimiter = null, continuationToken = token)
                // 批量删除（DeleteObjects，每批 ≤1000）：10 万文件的目录从 10 万请求压到 100 个
                page.entries.map { it.key }.chunked(1000).forEach { client.deleteObjects(bucket, it) }
                token = advancedToken(page, token)
            } while (page.truncated && token != null)
            client.deleteObject(bucket, "$key/")
        } else {
            client.deleteObject(bucket, key)
        }
    }

    override suspend fun rename(from: VfsUri, to: VfsUri): Boolean {
        val sourceBucket = bucketOf(from) ?: return false
        val destinationBucket = bucketOf(to) ?: return false
        if (sourceBucket != destinationBucket) return false
        try {
            stat(to)
            throw VfsException.Conflict(to)
        } catch (_: VfsException.NotFound) { }
        val fromKey = keyOf(from)
        val toKey = keyOf(to)
        val progress = bulkProgressCallback()
        withContext(env.dispatchers.vfs) {
            // 目标在复制前已确认不存在 → 不需要扫目标侧快照（回滚一定不会碰到用户原有对象）
            val copied = copyRecursive(sourceBucket, fromKey, toKey, targetKnownEmpty = true, onProgress = progress)
            try {
                // 只删**本次已确认复制成功**的源对象（旧实现重新枚举整个源前缀后全删：
                // 复制期间新写入的对象既不在目标里、又从源里消失 = 数据丢失）。
                deleteCopiedSources(sourceBucket, fromKey, copied.sourceKeys)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 复制已完成、源还在：**必须抛 SourceCleanupFailed**（MOVE 快路径只认它来标记
                // sourceCopied=true）。抛 Io 会把「目标已完整」这个语义丢掉，续传 / 断点判断随之出错。
                throw VfsException.SourceCleanupFailed(
                    from,
                    to,
                    detail = "已复制 ${copied.count} 个对象到 ${targetPrefixOf(sourceBucket, toKey)}；" +
                        "删除源失败：${e.message ?: e.javaClass.simpleName}，源仍在 ${from.displayPath}，可手动删除",
                )
            }
        }
        return true
    }

    override suspend fun serverSideCopy(from: VfsUri, to: VfsUri): Boolean {
        val sourceBucket = bucketOf(from) ?: return false
        val destinationBucket = bucketOf(to) ?: return false
        if (sourceBucket != destinationBucket) return false
        val progress = bulkProgressCallback()
        withContext(env.dispatchers.vfs) {
            copyRecursive(sourceBucket, keyOf(from), keyOf(to), onProgress = progress)
        }
        return true
    }

    /** 目标前缀的展示形式（错误文案用）：`s3://bucket/key/`。 */
    private fun targetPrefixOf(bucket: String, toKey: String): String =
        "s3://$bucket/${toKey.trim('/')}/"

    /**
     * 复制单个对象或整个前缀（`fromKey/` → `toKey/`，保留相对路径）。
     *
     * 三条硬约束（审计 🟡）：
     *  1. **源必须真的存在**：`head` 与 `list` 都为空 → [VfsException.NotFound]。
     *     旧实现直接返回，`rename` 于是「没复制任何东西也算成功」然后把源删了；
     *  2. 任一 `CopyObject` 失败（5xx / 限流 / 配额）→ 先**按已成功复制的 key 回删**，
     *     再把「目标前缀 + 已写入数量 + 回滚结果」拼进错误，重试前用户知道该清理什么；
     *  3. 回滚本身失败也要**如实报**（残留数量 + 前缀），绝不静默 —— 否则用户以为清干净了；
     *  4. **绝不删目标侧本来就有的 key**：`serverSideCopy` 允许目标已存在，那些 key 是被
     *     `CopyObject` 覆盖的（用户原有数据），回滚删掉等于把「被覆盖」变成「消失」。
     *
     * @param targetKnownEmpty 调用方已确认目标前缀不存在（`rename`）→ 省掉一次目标侧扫描
     * @param onProgress 每复制完一个对象回调一次；`total` = 首轮枚举出的对象数（多页时未知 → `-1`）
     *
     * @return 实际复制的对象数（成功摘要 / 后续报错引用）**与已确认复制成功的源 key 清单**
     *   （`rename` 只删这份清单 —— 见 [deleteCopiedSources]）
     */
    private suspend fun copyRecursive(
        bucket: String,
        fromKey: String,
        toKey: String,
        targetKnownEmpty: Boolean = false,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): CopyOutcome {
        // 目标在源前缀内（含同名）：分页列 "$fromKey/" 会把新写出来的 "$toKey/..." 也列进来，
        // 越复制越多（旧实现靠回滚把「目标爆炸」擦掉，症状是列表里先爆后空）。入口直接拒。
        // 措辞保持中性：这条判断对单个对象（文件）与目录同样适用。
        if (toKey == fromKey || toKey.startsWith("$fromKey/")) {
            throw VfsException.IllegalArgument(
                "不能把对象复制/移动到它自身或其子目录（包含子路径）：s3://$bucket/$fromKey",
            )
        }
        // 桶本身不是对象（空 key 的 HEAD 其实是 HeadBucket）：复制 / 改名在桶根上没有意义。
        // `rename` 的删源阶段以前靠 [deleteRecursive] 的空 key 兜底拦住它；改走「已复制清单」后
        // 必须在这里显式拦住，否则会拿空 key 发 CopyObject / DeleteObjects。
        if (fromKey.isEmpty()) throw VfsException.Unsupported(BUCKET_ROOT_COPY_MESSAGE)
        val sourceUri = VfsUri.of(scheme, bucket, "/$fromKey")
        if (client.head(bucket, fromKey) != null) {
            // 单对象：CopyObject 是原子的，失败不会留下半个目标；原样抛（类型语义不变）
            client.copyObject(bucket, fromKey, toKey)
            notifyProgress(onProgress, 1, 1)
            Logx.d("S3Vfs", "copied 1 object $fromKey → $toKey")
            return CopyOutcome(1, listOf(fromKey))
        }
        // 目录：先取第一页，既做「源是否存在」判定，也避免空复制被当成成功
        var page = client.listObjects(bucket, "$fromKey/", delimiter = null, continuationToken = null)
        if (page.entries.isEmpty() && !page.truncated) throw VfsException.NotFound(sourceUri)
        // total：首轮枚举就能数清（不多页）时才给准确值；多页时置 -1 表示「未知」，
        // 免得为了一个数字把整棵子树多扫一遍。
        val total = if (page.truncated) -1 else page.entries.size
        var token: String? = null
        var copied = 0
        val created = ArrayList<String>()
        // 已确认复制成功的源 key（`rename` 只删这份清单，绝不重新枚举源前缀）
        val copiedSources = ArrayList<String>()
        // 目标侧原有的 key（会被 CopyObject 覆盖，但回滚时**不能删**）
        var overwritten = 0
        val preexisting = if (targetKnownEmpty) emptySet() else existingTargetKeys(bucket, toKey)
        try {
            while (true) {
                page.entries.forEach { entry ->
                    val relative = entry.key.removePrefix("$fromKey/")
                    val target = "$toKey/$relative"
                    client.copyObject(bucket, entry.key, target)
                    copied++
                    copiedSources += entry.key
                    if (target in preexisting) overwritten++ else created += target
                    notifyProgress(onProgress, copied, total)
                }
                token = advancedToken(page, token)
                if (!page.truncated || token == null) break
                page = client.listObjects(bucket, "$fromKey/", delimiter = null, continuationToken = token)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消也要收拾干净：目标上不该留半份（回滚失败只记日志，别把取消变成另一个异常）
            rollbackCopied(bucket, created, swallow = true)
            throw e
        } catch (e: Exception) {
            throw partialCopyFailure(e, bucket, toKey, copied, created, overwritten)
        }
        if (copied > 0) Logx.i("S3Vfs", "copied $copied objects $fromKey/ → $toKey/")
        return CopyOutcome(copied, copiedSources)
    }

    /**
     * [copyRecursive] 的结果：复制数量 + **已确认复制成功的源 key 清单**。
     *
     * 清单是 `rename` 删源的唯一依据（见 [deleteCopiedSources]）：只有 `CopyObject` 返回
     * `200 + <CopyObjectResult>`（或 HEAD 复核通过）的 key 才会进这里，任何失败 / 断链
     * 都不会进 —— 于是「没确认成功就绝不删源」由数据结构保证，而不是靠调用方自觉。
     */
    private class CopyOutcome(val count: Int, val sourceKeys: List<String>)

    /** 进度回调：未设置时零开销；回调抛异常一律吞掉（进度不能破坏复制本身）。 */
    private fun notifyProgress(onProgress: ((Int, Int) -> Unit)?, done: Int, total: Int) {
        if (onProgress == null) return
        runCatching { onProgress(done, total) }
    }

    /** 目标前缀下**已存在**的 key 快照（一次分页扫描）：回滚时这些 key 必须排除。 */
    private suspend fun existingTargetKeys(bucket: String, toKey: String): Set<String> {
        val prefix = "${toKey.trimEnd('/')}/"
        val out = HashSet<String>()
        var token: String? = null
        while (true) {
            val page = client.listObjects(bucket, prefix, delimiter = null, continuationToken = token)
            page.entries.forEach { out += it.key }
            token = advancedToken(page, token)
            if (!page.truncated || token == null) break
        }
        return out
    }

    /**
     * 回滚已复制的对象。
     *
     * 删的是**本次新建的 key**（不是盲扫目标前缀，也不含目标侧原有的 key）：
     * `serverSideCopy` 允许目标已存在，那些 key 只是被覆盖，删掉等于把用户原有对象弄丢。
     *
     * @param swallow true = 调用方是取消路径，回滚失败只记日志（不再叠加异常）
     * @return 回滚失败时返回原因（供错误文案使用）；成功返回 null
     */
    private suspend fun rollbackCopied(bucket: String, created: List<String>, swallow: Boolean): String? {
        if (created.isEmpty()) return null
        return try {
            withContext(NonCancellable) {
                created.chunked(1000).forEach { client.deleteObjects(bucket, it) }
            }
            null
        } catch (e: Exception) {
            val reason = (e as? VfsException)?.message ?: e.message ?: e.javaClass.simpleName
            if (swallow) {
                Logx.w("S3Vfs", "取消后回滚失败，目标残留 ${created.size} 个对象：$reason", e)
            }
            reason
        }
    }

    /**
     * 复制中途失败 → 统一异常，文案要能直接指导用户下一步。
     *
     * 保留原始异常的**类型语义**（网络 / 配额 / 认证仍是原来的类别），只把上下文拼进文案。
     */
    private suspend fun partialCopyFailure(
        cause: Exception,
        bucket: String,
        toKey: String,
        copied: Int,
        created: List<String>,
        overwritten: Int,
    ): VfsException {
        val prefix = targetPrefixOf(bucket, toKey)
        val rollback = rollbackCopied(bucket, created, swallow = false)
        val state = if (rollback == null) {
            when {
                created.isNotEmpty() -> "已回滚本次新建的 ${created.size} 个对象"
                overwritten > 0 -> "本次没有新建对象，无需回滚"
                else -> "尚未写入任何对象"
            }
        } else {
            "回滚失败（$rollback），目标仍残留 ${created.size} 个对象，请手动删除 $prefix"
        }
        // 目标侧原本就有、被本次覆盖的那部分：回滚**不删**（删掉就是用户原有数据丢失），
        // 但必须让用户知道它们已被覆盖，需要自己核对。
        val overwrittenNote = if (overwritten > 0) {
            "（其中 $overwritten 个目标原本已存在、内容已被覆盖，未删除，请自行核对）"
        } else {
            ""
        }
        val reason = (cause as? VfsException)?.message ?: cause.message ?: cause.javaClass.simpleName
        val detail = "复制到 $prefix 失败：已写入 $copied 个对象，$state$overwrittenNote。原始原因：$reason"
        return when (cause) {
            is VfsException.Network -> VfsException.Network(cause.kind, detail, cause)
            is VfsException.Quota -> VfsException.Quota(detail)
            is VfsException.Auth -> VfsException.Auth(detail, cause.code)
            is VfsException.Permission -> VfsException.Permission(detail)
            else -> VfsException.ProtocolError(detail, cause)
        }
    }

    /**
     * 分页游标必须前进。
     *
     * 服务端（个别兼容实现 / 代理）回同一个 `NextContinuationToken` 时，`do/while` 会原地无限翻页，
     * 条目列表无界增长（大目录直接 OOM）。宁可报一条明确的协议错误，也不要把整机拖死。
     */
    private fun advancedToken(page: S3Client.ListResult, lastToken: String?): String? {
        val next = page.nextToken?.takeIf { it.isNotEmpty() } ?: return null
        if (next == lastToken) {
            throw VfsException.ProtocolError("分页游标未前进（continuation-token 重复：${next.take(64)}）")
        }
        return next
    }

    override fun openRead(uri: VfsUri, offset: Long, length: Long): VfsReader {
        val bucket = bucketOf(uri) ?: throw VfsException.Unsupported("请先选择 Bucket")
        return S3Reader(bucket, keyOf(uri), offset)
    }

    override suspend fun openWrite(uri: VfsUri, size: Long?, offset: Long): VfsWriter {
        if (offset > 0L) throw VfsException.Unsupported("S3 上传暂不支持偏移续写")
        val bucket = bucketOf(uri) ?: throw VfsException.Unsupported("请先选择 Bucket")
        return S3Writer(bucket, keyOf(uri), contentTypeOf(uri.name))
    }

    override suspend fun space(uri: VfsUri): SpaceInfo? = null

    override fun close() {
        client.close()
        _state.value = VfsState.Idle
    }

    private fun contentTypeOf(name: String): String =
        MimeTypes.of(name.substringAfterLast('.', "")) ?: "application/octet-stream"

    // ------------------------------------------------------------------ 流

    /** 读流失败 → 会话 [VfsState.Error]（只对网络类失败；认证 / 不存在等不动会话状态）。 */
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

    /** Range 读取：顺序流 + 任意位置读（流媒体验证过的工作方式） */
    private inner class S3Reader(private val bucket: String, private val key: String, start: Long) : VfsReader {

        private var pos: Long = start
        private var response: Response? = null
        private var stream: InputStream? = null

        override var size: Long? = null
            private set

        /**
         * 首读绑定的对象版本（服务端的 `ETag`）。
         *
         * 失败重开时用它发 `If-Match`：S3 是对象存储，两次 GET 之间对象完全可能被整体替换，
         * 而 Range 只是个字节偏移 —— 不校验版本就会把「新对象的这一段」接在旧对象后面，
         * 拼出一个看起来完整、实际是两代内容的文件。
         */
        override var etag: String? = null
            private set

        /** 首读的 `Last-Modified`（epoch 毫秒），供上层判断版本；`-1` = 未知。 */
        override var lastModified: Long = -1L
            private set

        /** 没有 ETag 时的条件续读退路：首读的 `Last-Modified` 响应头原样保存。 */
        private var lastModifiedHeader: String? = null

        override val supportsSeek: Boolean get() = true
        override val position: Long get() = pos

        override suspend fun seek(position: Long) {
            if (position != pos) {
                pos = position
                closeStream()
            }
        }

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = withContext(env.dispatchers.vfs) {
            val n = try {
                ensureStream()
                val active = stream!!
                readS3Cancellable({ closeStream() }) { active.read(buffer, offset, length) }
            } catch (e: Exception) {
                // 坏流留着也没用：下次 read 重新发 GET；原始 IOException 归一后再抛
                closeStream()
                throw readFailure(e)
            }
            if (n > 0) {
                pos += n
                markReadSuccess()
            }
            n
        }

        override suspend fun readFullyAt(position: Long, length: Int): ByteArray {
            val bytes = try {
                client.getBytes(bucket, key, offset = position, length = length.toLong())
            } catch (e: Exception) {
                // 响应体读到一半断开时 OkHttp 抛的是原始 IOException（getBytes 只包了请求阶段）
                throw readFailure(e)
            }
            if (bytes.isNotEmpty()) markReadSuccess()
            return bytes
        }

        /** 读异常归一 + 同步会话状态（认证 / 不存在 / 配额等已有语义原样保留）。 */
        private fun readFailure(e: Exception): VfsException =
            s3ReadFailure(e).also { publishReadFailure(it) }

        private suspend fun ensureStream() {
            if (stream != null) return
            val knownEtag = etag
            val knownModified = lastModifiedHeader
            val r = client.openGet(
                bucket = bucket,
                key = key,
                offset = pos,
                ifMatch = knownEtag,
                ifUnmodifiedSince = if (knownEtag == null) knownModified else null,
                preconditionFailedMessage = S3_READER_CHANGED,
            )
            response = r
            stream = r.body.byteStream()
            // 版本只在首读时绑定，重开不覆盖 —— 覆盖了就再也看不出对象变过
            if (etag == null) etag = r.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
            if (lastModifiedHeader == null) {
                lastModifiedHeader = r.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
                lastModified = parseHttpDateMillis(lastModifiedHeader)
            }
            val total = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: r.header("Content-Length")?.toLongOrNull()
            if (size == null) {
                size = total
            } else if (total != null && total != size) {
                // 服务端忽略了条件头（有的兼容实现不校验 If-Match）：总大小变化同样说明换了对象
                closeStream()
                throw VfsException.ProtocolError(S3_READER_CHANGED)
            }
        }

        private fun closeStream() {
            runCatching { stream?.close() }
            runCatching { response?.close() }
            stream = null
            response = null
        }

        override fun close() = closeStream()
    }

    /** 分片上传：缓冲满 8 MB 立刻上传一个 part（边传边分），commit 时合并 */
    private inner class S3Writer(
        private val bucket: String,
        private val key: String,
        private val contentType: String,
    ) : VfsWriter {

        private val buffer = ByteArrayOutputStream(PART_SIZE)
        private val parts = mutableListOf<Pair<Int, String>>()
        private var uploadId: String? = null
        private var total = 0L
        private var finished = false

        override val writtenBytes: Long get() = total
        override val resumable: Resumability get() = Resumability.NONE

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            var remaining = length
            var o = offset
            while (remaining > 0) {
                val take = minOf(remaining, PART_SIZE - this.buffer.size())
                this.buffer.write(buffer, o, take)
                total += take
                remaining -= take
                o += take
                if (this.buffer.size() >= PART_SIZE) flushPart()
            }
        }

        override suspend fun flush() = Unit

        private suspend fun flushPart() {
            if (buffer.size() == 0) return
            val id = uploadId ?: withContext(env.dispatchers.vfs) {
                client.createMultipart(bucket, key, contentType).also { uploadId = it }
            }
            val partNumber = parts.size + 1
            val bytes = buffer.toByteArray()
            buffer.reset()
            val etag = withContext(env.dispatchers.vfs) {
                client.uploadPart(bucket, key, id, partNumber, bytes)
            }
            parts += partNumber to etag
        }

        override suspend fun commit() {
            if (finished) return
            finished = true
            withContext(env.dispatchers.vfs) {
                val id = uploadId
                if (id == null) {
                    // 小文件：单次 PUT
                    client.putBytes(bucket, key, buffer.toByteArray(), contentType)
                } else {
                    flushPart()
                    client.completeMultipart(bucket, key, id, parts)
                }
            }
            Logx.d("S3Vfs", "commit s3://$bucket/$key ($total bytes, ${parts.size} parts)")
        }

        override suspend fun abort() {
            finished = true
            runCatching {
                val id = uploadId ?: return@runCatching
                withContext(env.dispatchers.vfs) { client.abortMultipart(bucket, key, id) }
            }
        }

        override fun close() = Unit
    }

    class Factory : VfsFactory {
        override val scheme: String get() = "s3"

        override fun create(config: ConnectionConfig, secret: String?, env: VfsEnv): VirtualFileSystem =
            S3Vfs(S3Config.from(config, secret, env.trustSelfSignedDefault()), env)
    }

    companion object {
        /** 8 MB 分片（S3 最小 5 MB） */
        private const val PART_SIZE = 8 * 1024 * 1024

        /**
         * 桶根删除的拒绝文案：S3 的桶不是对象 —— 空 key 的 DELETE 实际是 DeleteBucket。
         */
        internal const val BUCKET_ROOT_DELETE_MESSAGE =
            "请先进入 Bucket 内部删除内容（桶本身不是对象：在这里删除会删掉整个桶，含桶策略 / 生命周期 / 版本化）"

        /** 桶根复制 / 改名的拒绝文案（空 key 的 HEAD 是 HeadBucket，不是对象）。 */
        internal const val BUCKET_ROOT_COPY_MESSAGE =
            "请先进入 Bucket 内部复制 / 移动内容（Bucket 本身不是对象）"

        /** 自定义下载域名的直链（播放/分享用） */
        fun directUrl(cfg: S3Config, bucket: String, key: String): String = S3Client.downloadUrl(cfg, bucket, key)
    }
}

/**
 * 读流异常 → 统一口径（与 WebDAV `DavReader` 一致；S3 / SFTP / SMB / FTP 各有一份，改动请同步）。
 *
 * （与 [S3_READER_CHANGED] 一起：前者是「读着读着断了」，后者是「对象换了版本」。）
 *
 * `S3Client` 只在**请求阶段**归一错误（HTTP 状态 / 连接失败）；响应体读到一半断开时
 * OkHttp 抛的是原始 IOException，旧实现把它直接交给上层 —— `TransferTask` 用 `e.message`
 * 生成失败原因，用户看到「unexpected end of stream」，顶部会话状态还写着「就绪」。
 *
 * 规则：取消原样透传；已是 [VfsException]（认证 / 不存在 / 协议错误）原样返回；
 * 超时 → [VfsException.Network.Kind.TIMEOUT]，其余 IO → UNREACHABLE，文案「读取中断：…，可重试」；
 * 非 IO 的意外异常 → 协议错误（不冒充网络问题）。
 *
 * 纯函数，无 Android 依赖 —— 可纯 JVM 单测（见 `S3ProtocolRegressionTest`）。
 */
internal fun s3ReadFailure(e: Exception): VfsException {
    if (e is kotlinx.coroutines.CancellationException) throw e
    if (e is VfsException) return e
    val detail = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
    if (e is java.net.SocketTimeoutException || detail.contains("timed out", ignoreCase = true)) {
        return VfsException.Network(VfsException.Network.Kind.TIMEOUT, "读取中断：$detail，可重试", e)
    }
    if (e is IOException) {
        return VfsException.Network(VfsException.Network.Kind.UNREACHABLE, "读取中断：$detail，可重试", e)
    }
    return VfsException.ProtocolError("读取中断：$detail", e)
}

/**
 * 续读时发现**对象已换版本**（条件续读 412 / 总大小变化）。
 *
 * 这里是终态错误，不做「重试」「续拼」：S3 的 Range 只是字节偏移，把新版本的后半段接在
 * 旧版本的前半段后面，会产出看起来完整、实际是两代内容的文件（视频花屏、压缩包校验失败）。
 */
private const val S3_READER_CHANGED = "对象已在服务端变化，请重新打开"

/** `Last-Modified`（RFC 1123）→ epoch 毫秒；解析不了返回 `-1`。 */
private fun parseHttpDateMillis(value: String?): Long = value?.let { raw ->
    runCatching {
        java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli()
    }.getOrDefault(-1L)
} ?: -1L
