package com.u707t.panelfm.open

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.common.PanelDispatchers
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.local.LocalVolumes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger


/**
 * 接收外部 App 交来的文件（`content://`）：
 *  - `ACTION_VIEW` 单文件：能反查到真实路径就定位原文件，否则复制到接收目录；
 *  - `ACTION_SEND` / `ACTION_SEND_MULTIPLE`：多文件，逐项同样处理。
 *
 * Provider 操作用 CancellationSignal；取消时同时关闭已打开的描述符。
 */
class IncomingFileReceiver(
    private val context: Context,
    private val appDirs: AppDirs,
    private val dispatchers: PanelDispatchers,
    private val scope: CoroutineScope,
) {
    /**
     * 外部文件能反查到真实路径时，是「定位原文件」还是「照旧复制一份预览」。
     *
     * 初值 **false** 是刻意的保守值，不是产品默认：设置流是异步首读，
     * 冷启动到第一次外部打开之间可能还没读到用户设置。此时若按「默认开启」处理，
     * 用户明明关掉了开关却仍被定位一次。宁可先按旧行为复制（可由「保存到当前窗格」补救），
     * 也不要违背用户的显式选择。设置读到后立即覆盖为真实值。
     */
    @Volatile
    var preferLocate: Boolean = false

    private val _state = MutableStateFlow<IncomingState>(IncomingState.Idle)
    val state: StateFlow<IncomingState> = _state

    private val generation = AtomicInteger(0)
    private val operationLock = Any()
    private val active = LinkedHashMap<Int, ActiveReceive>()

    /**
     * 只在「正在写」期间受保护的名字（`.part` 与即将 rename 的目标名）。
     *
     * 旧实现把成功接收的 `target.name` 永久留在保护集合里，`IncomingCache.cleanup` 命中后
     * 连年龄和容量两条规则一起跳过 —— 同一文件「用其他应用打开」三次就会常驻三份
     * （1.5 GB 视频 ≈ 4.5 GB），与 `docs/OPEN-WITH.md` 承诺的 512 MB 上限矛盾。
     * 现在保护范围只到「写入中 + 当前 Ready/Batch 引用」，状态离开 Ready/Batch 后
     * 立刻可以被清理（判定见 [IncomingCache.protectionNames]）。
     */
    private val writingNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 已被预览 / 编辑器打开的副本名（租约，审计 🔵3）。
     *
     * `AppRoot` 进预览前会 `consume()` 把状态打回 Idle，那一份副本随即变成「普通缓存文件」，
     * 下一次容量清理（512 MB 上限）就可能把正在看的东西删掉 —— 视频播一半黑屏、
     * 翻页报「文件不存在」、编辑器保存失败。租约让接收器继续记住「这一份还在用」。
     *
     * 接线点：`AppRoot` 的 `DisposableEffect(previewingUri)` —— 进入预览/编辑器时
     * `leaseCopy(uri)`，离开预览即归还（`onDispose { releaseCopy(uri) }`）。
     * 编辑器是从预览里进的，所以同一处覆盖两条路径；租约计数保证「预览里再进编辑器」时
     * 先退出的那一层不会把租约撤掉。
     */
    private val leasedCopies = IncomingLeases()

    /** 预览 / 编辑器进入时登记租约（可重入：同一份被两处同时打开时以计数为准）。 */
    fun leaseCopy(name: String) {
        leasedCopies.acquire(name)
    }

    /** [leaseCopy] 的 URI 版本：只对「接收文件」卷生效，其他卷静默忽略。 */
    fun leaseCopy(uri: VfsUri) {
        if (uri.authority != LocalVolumes.AUTHORITY_INCOMING) return
        leaseCopy(uri.path.trim('/').substringAfterLast('/'))
    }

    /** 退出预览 / 编辑器时归还租约；返回 true 表示已无租约（该名字重新受清理规则约束）。 */
    fun releaseCopy(name: String): Boolean = leasedCopies.release(name)

    fun releaseCopy(uri: VfsUri): Boolean {
        if (uri.authority != LocalVolumes.AUTHORITY_INCOMING) return true
        return releaseCopy(uri.path.trim('/').substringAfterLast('/'))
    }

    /** 本次清理要保护的名字：写入中的临时名 + 当前状态引用的副本名 + 正在被预览/编辑的副本名。 */
    private fun protectionNames(): Set<String> =
        IncomingCache.protectionNames(_state.value, writingNames, leasedCopies.names())

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private class ReceiveOperation {
        val signal = CancellationSignal()
        private val lock = Any()
        private val resources = LinkedHashSet<Closeable>()
        @Volatile var cancelled = false
            private set

        fun attach(resource: Closeable) {
            val closeNow = synchronized(lock) {
                if (cancelled) true else {
                    resources += resource
                    false
                }
            }
            if (closeNow) runCatching { resource.close() }
        }

        fun release(resource: Closeable) {
            synchronized(lock) { resources.remove(resource) }
        }

        fun markCancelled(): List<Closeable> {
            cancelled = true
            return synchronized(lock) { resources.toList().also { resources.clear() } }
        }

        fun closeCancelledResources(close: List<Closeable>) {
            runCatching { signal.cancel() }
            close.forEach { runCatching { it.close() } }
        }

        fun finish() {
            val remaining = synchronized(lock) { resources.toList().also { resources.clear() } }
            remaining.forEach { runCatching { it.close() } }
        }
    }

    /**
     * 一次在途接收。
     *
     * [uri]：单文件是原始 `content://`；批量是**合成 URI**（`content://panelfm.batch/<hash>`），
     * 只为让 `cancel()` 能按 `active` 表停掉整批。
     *
     * [batchKey]：批量接收的去重键（`contentUris.joinToString("|")`，2026-12-22 审计复核 🟡2）。
     * 旧实现拿 `it.uri.toString()` 和 `batchKey` 比 —— 登记的是合成 URI，永远不相等，
     * 于是 Activity 重建 / 系统重投 SEND 时整批重复复制：产出 `a.pdf` + `a (1).pdf`，
     * 第一遍成为没人引用的孤儿。现在把键存进条目、按字段比较。
     */
    private class ActiveReceive(
        val generation: Int,
        val uri: Uri,
        val operation: ReceiveOperation,
        val batchKey: String? = null,
    ) {
        var job: Job? = null
    }

    /**
     * Returns true when an ACTION_VIEW / ACTION_SEND intent was accepted or reported to the UI.
     *
     * 两条入口共用：
     *  - `ACTION_VIEW`（打开方式，单文件）：先尝试反查真实路径，能定位就定位原文件；
     *  - `ACTION_SEND` / `ACTION_SEND_MULTIPLE`（分享面板）：多文件，逐项定位或复制。
     */
    fun handle(intent: Intent?, resumePersisted: Boolean = false): Boolean {
        val action = intent?.action
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
            return handleSend(intent)
        }
        if (action != Intent.ACTION_VIEW) return false
        val uri = intent.data
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            ?: run {
                _state.value = IncomingState.Error("没有收到文件")
                return true
            }
        if (uri.scheme != "content") {
            _state.value = IncomingState.Error("只支持 content:// 文件（收到 ${uri.scheme}://）")
            clearPersistedRequest()
            return true
        }

        val cancelled = ArrayList<Pair<ActiveReceive, List<Closeable>>>()
        synchronized(operationLock) {
            // Configuration Activity recreation must not duplicate an active copy. A process restart
            // has an empty active map and resumes the persisted URI below.
            // 已被取消、但还卡在 provider 调用里的同 URI 任务不算「正在跑」：否则用户重开同一个文件
            // 会被这条僵尸条目挡住（返回 true 却什么都不做）。
            active.values.firstOrNull { it.uri == uri && it.job?.isActive == true && !it.operation.cancelled }?.let {
                return true
            }
            if (resumePersisted) {
                persistedReady(uri.toString())?.let {
                    _state.value = it
                    return true
                }
                recoverRenamedTarget(uri.toString())?.let {
                    _state.value = it
                    return true
                }
            }
            // 先按「真正在跑」的数量判上限，再决定要不要让新请求顶掉旧的。
            // 旧实现先取消、再看 active.size：被取消但还卡在 provider 阻塞调用里的条目
            // 会把新请求直接顶成「接收任务过多」—— 旧的停了、新的也没收下（两头空）。
            val live = active.values.count { it.job?.isActive == true && !it.operation.cancelled }
            if (live >= MAX_IN_FLIGHT) {
                _state.value = IncomingState.Error("接收任务过多：请等待当前文件处理结束后重试")
                return true
            }
            val pending = active.values.filter { it.uri != uri }
            pending.forEach { old ->
                cancelled += old to old.operation.markCancelled()
            }
            // Keep cancelled operations in this map until their blocking provider call actually exits.
            cancelOutsideLock(cancelled)
            // A fresh request must not inherit the previous URI's target/name/Ready fields. A
            // recreation of the same request keeps these fields so it can resume idempotently.
            val samePending = prefs.getString(KEY_PENDING_URI, null) == uri.toString()
            if (!(resumePersisted && samePending)) {
                val editor = prefs.edit()
                    .remove(KEY_PENDING_NAME).remove(KEY_PENDING_MIME).remove(KEY_PENDING_SIZE)
                    .remove(KEY_PENDING_TARGET).remove(KEY_READY_URI).remove(KEY_READY_NAME)
                    .remove(KEY_READY_MIME).remove(KEY_READY_SIZE)
                    .putString(KEY_PENDING_URI, uri.toString())
                if (!editor.commit()) {
                    _state.value = IncomingState.Error("无法保存接收状态，未开始读取文件")
                    return true
                }
            }
            val gen = generation.incrementAndGet()
            val operation = ReceiveOperation()
            val entry = ActiveReceive(gen, uri, operation)
            active[gen] = entry
            _state.value = IncomingState.Copying("正在读取…", 0, -1)
            entry.job = scope.launch {
                try {
                    withContext(dispatchers.io) {
                        operation.signal.throwIfCanceledCompat()
                        val (rawName, size) = queryNameAndSize(uri, operation)
                        val suppliedMime = intent.type?.takeIf { it.isNotBlank() && it != "*/*" }
                        // getType has no CancellationSignal overload. Keep this optional call inside
                        // the bounded receiver worker pool, and prefer MIME supplied by the caller.
                        val mime = suppliedMime ?: runCatching {
                            context.contentResolver.getType(uri)
                        }.getOrNull()
                        val name = displayName(rawName, uri, mime)
                        if (size > MAX_BYTES) {
                            failIfCurrent(gen, "文件超过 ${Fmt.size(MAX_BYTES)}，暂不支持直接打开")
                            return@withContext
                        }
                        // 先试「定位原文件」：能拿到可浏览的真实路径就不复制。
                        // 这一步失败一律降级为原来的复制流程，绝不让它影响收文件。
                        val located = if (preferLocate) locate(uri, name, mime, size) else null
                        if (located != null) {
                            if (generation.get() == gen && !operation.cancelled) _state.value = located
                            clearPersistedRequest()
                            return@withContext
                        }
                        copy(uri, name, mime, size, gen, operation)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OperationCanceledException) {
                    if (!entry.operation.cancelled) failIfCurrent(gen, "来源应用取消了文件读取")
                } catch (e: Exception) {
                    if (generation.get() == gen && !operation.cancelled) {
                        Logx.w("Incoming", "prepare failed: ${e.message}", e)
                        _state.value = IncomingState.Error(friendlyMessage(e))
                        clearPersistedRequest()
                    }
                } finally {
                    synchronized(operationLock) { active.remove(gen) }
                    operation.finish()
                }
            }
        }
        return true
    }

    /**
     * 分享面板入口（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）。
     *
     * 与 `ACTION_VIEW` 的差别：
     *  - 可能是多个文件，逐项处理；
     *  - 每一项仍然「能定位就定位、不能定位就复制」，所以最终状态是 [IncomingState.Batch]；
     *  - 单项失败不影响其他项，失败原因按文件名汇总。
     *
     * 这里不落 `pending/ready` 偏好（那是给单文件重建恢复用的）；改为与 VIEW 同口径的
     * 「同一批 URI 已有在跑的任务就不重复启动」，避免配置变化重建时把整批文件再复制一遍
     * （那会产出 `a.pdf` + `a (1).pdf` 两份副本）。
     */
    private fun handleSend(intent: Intent): Boolean {
        val uris = collectSendUris(intent)
        if (uris.isEmpty()) {
            _state.value = IncomingState.Error("没有收到文件")
            return true
        }
        val contentUris = uris.filter { it.scheme == "content" }
        if (contentUris.isEmpty()) {
            _state.value = IncomingState.Error("只支持 content:// 文件（收到 ${uris.first().scheme}://）")
            return true
        }
        val batchKey = contentUris.joinToString("|") { it.toString() }
        synchronized(operationLock) {
            // 同一批文件已有任务在跑（Activity 重建 / 系统重复投递）：不重复复制。
            // 已取消的僵尸条目不算（同 handle()：否则重新分享同一批会被挡掉）。
            // 比较的是条目里的 batchKey 字段，不是 uri —— 登记进 active 的是合成 URI，
            // 拿它跟 batchKey 比永远不相等（审计 🟡2）。
            if (active.values.any { it.batchKey == batchKey && it.job?.isActive == true && !it.operation.cancelled }) return true
            // 只数「真正在跑」的：被取消但还没退出阻塞调用的条目不算（否则会把新请求误顶成「任务过多」）。
            val live = active.values.count { it.job?.isActive == true && !it.operation.cancelled }
            if (live >= MAX_IN_FLIGHT) {
                _state.value = IncomingState.Error("接收任务过多：请等待当前文件处理结束后重试")
                return true
            }
            val gen = generation.incrementAndGet()
            val operation = ReceiveOperation()
            // 用批量的「聚合 URI」登记进 active：cancel() 靠它才能停掉正在跑的批量复制。
            val entry = ActiveReceive(
                generation = gen,
                uri = Uri.parse("content://panelfm.batch/${batchKey.hashCode()}"),
                operation = operation,
                batchKey = batchKey,
            )
            active[gen] = entry
            _state.value = IncomingState.Copying("正在接收 ${contentUris.size} 个文件…", 0, -1)
            entry.job = scope.launch {
                val items = mutableListOf<IncomingState.BatchItem>()
                val failed = mutableListOf<String>()
                // 本批已写出的副本名：Batch 状态要等全部项处理完才发布，期间它们仍需受保护。
                val batchCopied = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                try {
                    withContext(dispatchers.io) {
                        contentUris.forEachIndexed { index, uri ->
                            currentCoroutineContext().ensureActive()
                            if (generation.get() != gen || operation.cancelled) {
                                throw CancellationException("send cancelled")
                            }
                            _state.value = IncomingState.Copying("正在接收 ${index + 1}/${contentUris.size}…", 0, -1)
                            // 每项用一个独立 operation 并确保收尾：queryNameAndSize 会把游标登记进去，
                            // 不 finish() 就会把 Cursor 一直挂在这个临时对象上等 GC。
                            val itemOperation = ReceiveOperation()
                            val (rawName, size) = try {
                                queryNameAndSize(uri, itemOperation)
                            } catch (e: Exception) {
                                null to -1L
                            } finally {
                                itemOperation.finish()
                            }
                            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                            val name = displayName(rawName, uri, mime)
                            if (size > MAX_BYTES) {
                                failed += "$name：超过 ${Fmt.size(MAX_BYTES)}"
                                return@forEachIndexed
                            }
                            val located = locate(uri, name, mime, size)
                            if (located != null) {
                                items += IncomingState.BatchItem(
                                    name = located.name,
                                    uri = located.uri,
                                    isCopy = false,
                                    mime = located.mime,
                                    size = located.size,
                                )
                                return@forEachIndexed
                            }
                            val copied = runCatching { copyForBatch(uri, name, mime, gen, batchCopied) }
                            copied.onSuccess { items += it; batchCopied += it.name }
                                .onFailure { failed += "$name：${friendlyMessage(it)}" }
                        }
                    }
                    if (generation.get() == gen && !operation.cancelled) {
                        _state.value = batchResultOf(items, failed)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (generation.get() == gen && !operation.cancelled) {
                        Logx.w("Incoming", "send failed: ${e.message}", e)
                        _state.value = IncomingState.Error(friendlyMessage(e))
                    }
                } finally {
                    synchronized(operationLock) { active.remove(gen) }
                    operation.finish()
                    // 状态已发布：仍被 Batch 引用的名字由 protectionNames() 继续保护，
                    // 其余名字立即交还清理规则（旧实现让它们永久豁免，与容量上限矛盾）。
                    writingNames.removeAll(batchCopied)
                }
            }
        }
        return true
    }

    /** `ACTION_SEND_MULTIPLE` 的 `EXTRA_STREAM` 列表 + `clipData` 里的 URI，去重保序。 */
    private fun collectSendUris(intent: Intent): List<Uri> {
        val out = LinkedHashSet<Uri>()
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let(out::add)
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(out::add)
                intent.data?.let(out::add)
            }
            else -> {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach { out.add(it) }
                intent.data?.let(out::add)
            }
        }
        return out.toList()
    }

    /**
     * 反查并构造「定位原文件」状态。返回 null = 不能定位（调用方走复制）。
     *
     * 判定逻辑在 [decideLocate]（纯函数，有单测）：受保护目录、未知路径、开关关闭
     * 全部降级为复制，绝不因为「定位」这个可选功能让收文件失败。
     */
    private fun locate(uri: Uri, name: String, mime: String?, size: Long): IncomingState.Located? {
        if (!preferLocate) return null
        val resolved = when (val location = ContentPathResolver(context.contentResolver).resolve(uri)) {
            is ContentLocation.Located -> location.absolutePath
            is ContentLocation.Protected -> {
                Logx.i("Incoming", "path is protected, falling back to copy: ${location.absolutePath}")
                null
            }
            ContentLocation.Unknown -> null
        }
        return when (val decision = decideLocate(preferLocate, resolved)) {
            is LocateDecision.Locate -> {
                Logx.i("Incoming", "located original file: ${decision.authority}${decision.relativePath}")
                IncomingState.Located(
                    VfsUri.of("local", decision.authority, decision.relativePath),
                    name,
                    mime,
                    size,
                )
            }
            LocateDecision.Copy -> null
        }
    }

    /**
     * 批量接收用：复制到接收目录并直接返回条目（不写单文件的 pending/ready 偏好）。
     *
     * 空间与取消保护必须与单文件 [copy] 同口径 —— 这是从它复制出来的一段，
     * 早期版本漏掉了起始空间预检、逐块剩余空间、逐块取消和连续零读保护，
     * 结果「分享 3 个 1.5 GB 文件」能把应用私有目录写满，点取消也要等整项写完。
     *
     * @param gen 本次批量接收的代际号；用它做 `.part` 后缀，避免与其它批次撞名。
     * @param batchCopied 本批已经写好的副本名，写入期间的清理要绕开它们。
     */
    private fun copyForBatch(
        uri: Uri,
        name: String,
        mime: String?,
        gen: Int,
        batchCopied: Set<String>,
    ): IncomingState.BatchItem {
        val dir = File(appDirs.incomingDir)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建缓存目录")
        // 本批已经写好的副本也要保护：Batch 状态要等全部项处理完才发布，
        // 中途清理不能把前面的成果删掉。
        IncomingCache.cleanup(dir, protectedNames = protectionNames() + batchCopied)
        val initialFree = dir.usableSpace
        if (initialFree <= 0L) throw IOException("无法确认缓存可用空间，已停止接收以保护设备存储")
        val target = uniqueIncomingTarget(dir, name)
        val part = File(dir, "${target.name}.$gen$PART_SUFFIX")
        writingNames += target.name
        writingNames += part.name
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var copied = 0L
                    var zeroReads = 0
                    while (true) {
                        // 与 copy() 同口径：取消要能在块之间生效，不能等整项写完。
                        if (generation.get() != gen) throw CancellationException("send cancelled")
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) {
                            if (++zeroReads >= MAX_EMPTY_READS) throw IOException("来源应用连续返回空数据")
                            continue
                        }
                        zeroReads = 0
                        copied += count
                        if (copied > MAX_BYTES) throw IOException("文件超过 ${Fmt.size(MAX_BYTES)}")
                        val freeNow = dir.usableSpace
                        if (freeNow > 0 && count.toLong() + MIN_FREE_BYTES > freeNow) {
                            throw IOException("缓存空间不足：至少保留 ${Fmt.size(MIN_FREE_BYTES)} 可用空间")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            } ?: throw IOException("无法读取文件")
            if (!moveNoReplace(part, target)) throw IOException("无法保存接收文件")
            return IncomingState.BatchItem(
                name = target.name,
                uri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/${target.name}"),
                isCopy = true,
                mime = mime,
                size = target.length(),
            )
        } catch (e: Exception) {
            part.delete()
            writingNames.remove(target.name)
            throw e
        } finally {
            // 只有 `.part` 一定退出保护；成功接收的目标名由调用方在 Batch 状态发布时交还，
            // 未发布（失败 / 取消）的名字在 handleSend 的 finally 里统一清理。
            writingNames.remove(part.name)
        }
    }


    private fun cancelOutsideLock(entries: List<Pair<ActiveReceive, List<Closeable>>>) {
        entries.forEach { (entry, resources) ->
            scope.launch(dispatchers.io) {
                entry.job?.cancel()
                entry.operation.closeCancelledResources(resources)
            }
        }
    }

    /** Cancel the provider request itself, close open descriptors, and remove its temporary copy. */
    fun cancel() {
        synchronized(operationLock) {
            generation.incrementAndGet()
            val cancellations = active.values.map { entry -> entry to entry.operation.markCancelled() }
            cancelOutsideLock(cancellations)
        }
        clearPersistedRequest()
        _state.value = IncomingState.Idle
    }

    /** Acknowledging Ready keeps its durable URI→cache mapping for Activity/process recreation. */
    fun consume() {
        if (_state.value !is IncomingState.Ready) clearPersistedRequest()
        _state.value = IncomingState.Idle
    }

    fun cleanupNow() {
        scope.launch {
            runCatching {
                withContext(dispatchers.io) { IncomingCache.cleanup(File(appDirs.incomingDir), protectedNames = protectionNames()) }
            }.onFailure { Logx.w("Incoming", "cleanup failed: ${it.message}", it) }
        }
    }

    @SuppressLint("UsableSpace")
    private suspend fun copy(
        uri: Uri,
        name: String,
        mime: String?,
        declaredSize: Long,
        gen: Int,
        operation: ReceiveOperation,
    ) {
        val dir = File(appDirs.incomingDir)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建缓存目录")
        IncomingCache.cleanup(dir, protectedNames = protectionNames())

        val persistedTarget = prefs.getString(KEY_PENDING_TARGET, null)
            ?.takeIf { prefs.getString(KEY_PENDING_URI, null) == uri.toString() }
        val target = persistedTarget?.let { File(dir, it) }
            ?.takeIf { it.parentFile == dir && !it.exists() }
            ?: uniqueIncomingTarget(dir, name)
        val part = File(dir, "${target.name}.${gen}$PART_SUFFIX")
        // 先落 pending 偏好，再登记保护名：commit 失败会抛 IOException，
        // 若名字已经进了集合，这次失败就会把两个名字永久留在保护集合里 ——
        // 正是本次要消灭的「永久豁免」同型 bug。
        if (!prefs.edit().putString(KEY_PENDING_NAME, name).putString(KEY_PENDING_MIME, mime)
                .putLong(KEY_PENDING_SIZE, declaredSize).putString(KEY_PENDING_TARGET, target.name).commit()
        ) throw IOException("无法保存接收文件状态")
        writingNames += target.name
        writingNames += part.name

        var copied = 0L
        try {
            val initialFree = dir.usableSpace
            if (initialFree <= 0L) {
                throw IOException("无法确认缓存可用空间，已停止接收以保护设备存储")
            }
            if (declaredSize > 0 && declaredSize + MIN_FREE_BYTES > initialFree) {
                throw IOException("缓存空间不足：需要 ${Fmt.size(declaredSize)}，可用 ${Fmt.size(initialFree)}")
            }
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r", operation.signal)
                ?: throw IOException("无法读取文件")
            operation.attach(descriptor)
            try {
                val input = FileInputStream(descriptor.fileDescriptor)
                operation.attach(input)
                try {
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var lastReport = 0L
                        var zeroReads = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (operation.cancelled) throw CancellationException("incoming copy cancelled")
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) {
                                if (++zeroReads >= MAX_EMPTY_READS) throw IOException("来源应用连续返回空数据")
                                continue
                            }
                            zeroReads = 0
                            copied += count
                            if (copied > MAX_BYTES) throw IOException("文件超过 ${Fmt.size(MAX_BYTES)}，暂不支持直接打开")
                            // The declared metadata may be wrong or malicious. Check current free space
                            // on every chunk; usableSpace already accounts for bytes written so far.
                            val freeNow = dir.usableSpace
                            if (freeNow > 0 && count.toLong() + MIN_FREE_BYTES > freeNow) {
                                throw IOException("缓存空间不足：至少保留 ${Fmt.size(MIN_FREE_BYTES)} 可用空间")
                            }
                            output.write(buffer, 0, count)
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= REPORT_MS && generation.get() == gen) {
                                lastReport = now
                                _state.value = IncomingState.Copying(target.name, copied, declaredSize)
                            }
                        }
                        if (declaredSize > 0 && copied != declaredSize) {
                            throw IOException("来源应用报告 ${Fmt.size(declaredSize)}，实际读取 ${Fmt.size(copied)}；文件可能不完整")
                        }
                        output.flush()
                        output.fd.sync()
                    }
                } finally {
                    operation.release(input)
                    runCatching { input.close() }
                }
            } finally {
                operation.release(descriptor)
                runCatching { descriptor.close() }
            }

            currentCoroutineContext().ensureActive()
            if (generation.get() != gen || operation.cancelled) throw CancellationException("incoming copy cancelled")
            if (!moveNoReplace(part, target)) throw IOException("无法保存接收文件（目标冲突或 rename 失败）")
            if (generation.get() != gen || operation.cancelled) {
                target.delete()
                throw CancellationException("incoming copy cancelled")
            }
            val ready = IncomingState.Ready(
                uri = VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/${target.name}"),
                name = target.name,
                mime = mime,
                size = target.length(),
            )
            val saved = prefs.edit()
                .putString(KEY_READY_URI, uri.toString())
                .putString(KEY_READY_NAME, ready.name)
                .putString(KEY_READY_MIME, ready.mime)
                .putLong(KEY_READY_SIZE, ready.size)
                .commit()
            if (!saved) {
                target.delete()
                throw IOException("无法保存接收完成状态")
            }
            if (generation.get() == gen) _state.value = ready
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: Exception) {
            part.delete()
            if (generation.get() == gen && !operation.cancelled) {
                Logx.w("Incoming", "copy failed: ${e.message}", e)
                _state.value = IncomingState.Error(friendlyMessage(e))
                clearPersistedRequest()
            }
        } finally {
            // 写入结束（成功 / 失败 / 取消）：两个名字都交还清理规则。
            // 成功时 Ready 状态已发布，protectionNames() 会继续保护这一份当前引用；
            // 失败时文件已删除，也不该再豁免。
            writingNames.remove(part.name)
            writingNames.remove(target.name)
        }
    }

    private fun queryNameAndSize(uri: Uri, operation: ReceiveOperation): Pair<String?, Long> {
        var name: String? = null
        var size = -1L
        val cursor = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
            operation.signal,
        ) ?: return null to size
        operation.attach(cursor)
        try {
            cursor.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !it.isNull(nameIndex)) name = it.getString(nameIndex)
                    val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !it.isNull(sizeIndex)) size = it.getLong(sizeIndex)
                }
            }
        } finally {
            operation.release(cursor)
            runCatching { cursor.close() }
        }
        return name to size
    }

    private fun persistedReady(requestUri: String): IncomingState.Ready? {
        if (prefs.getString(KEY_READY_URI, null) != requestUri) return null
        val name = prefs.getString(KEY_READY_NAME, null) ?: return null
        val file = File(appDirs.incomingDir, name)
        if (!file.isFile) return null
        // 不再把名字塞进保护集合：返回的 Ready 一旦发布，protectionNames() 会按状态保护它；
        // 这里加进去等于永久豁免，正是审计 🟡5 的根因。
        return IncomingState.Ready(
            VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/${file.name}"),
            name,
            prefs.getString(KEY_READY_MIME, null),
            file.length(),
        )
    }

    private fun recoverRenamedTarget(requestUri: String): IncomingState.Ready? {
        if (prefs.getString(KEY_PENDING_URI, null) != requestUri) return null
        val name = prefs.getString(KEY_PENDING_TARGET, null) ?: return null
        val target = File(appDirs.incomingDir, name)
        if (target.parentFile != File(appDirs.incomingDir) || !target.isFile) return null
        // 同上：不在恢复路径里永久豁免，Ready 发布后由状态来决定保护期。
        // rename is the final data operation. If the process died before writing the Ready marker,
        // absence of this request's .part file means the completed cache object can be replayed.
        // 判定必须精确到「本次接收的这个目标」（审计 🔵4）：旧的
        // `startsWith(target.name + ".") && endsWith(".part")` 会让目标 `a` 命中别的接收留下的
        // `a.pdf.3.part`，把已完成的副本误判成半成品而放弃恢复。
        val hasPart = target.parentFile?.listFiles()?.any { isPartArtifactOf(it.name, target.name) } == true
        if (hasPart) return null
        val ready = IncomingState.Ready(
            VfsUri.of("local", LocalVolumes.AUTHORITY_INCOMING, "/${target.name}"),
            target.name,
            prefs.getString(KEY_PENDING_MIME, null),
            target.length(),
        )
        prefs.edit().putString(KEY_READY_URI, requestUri).putString(KEY_READY_NAME, ready.name)
            .putString(KEY_READY_MIME, ready.mime).putLong(KEY_READY_SIZE, ready.size).commit()
        return ready
    }

    private fun failIfCurrent(gen: Int, message: String) {
        if (generation.get() == gen) {
            _state.value = IncomingState.Error(message)
            clearPersistedRequest()
        }
    }

    private fun clearPersistedRequest() {
        prefs.edit().remove(KEY_PENDING_URI).remove(KEY_PENDING_NAME).remove(KEY_PENDING_MIME)
            .remove(KEY_PENDING_SIZE).remove(KEY_PENDING_TARGET)
            .remove(KEY_READY_URI).remove(KEY_READY_NAME).remove(KEY_READY_MIME).remove(KEY_READY_SIZE)
            .commit()
    }

    private fun displayName(raw: String?, uri: Uri, mime: String?): String {
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "incoming-${System.currentTimeMillis()}"
        val sanitized = sanitizeIncomingName(raw?.takeIf { it.isNotBlank() } ?: fallback)
        val dot = sanitized.lastIndexOf('.')
        if (dot > 0 && sanitized.substring(dot + 1).isNotBlank()) return sanitized
        val extension = mime?.takeIf { it.isNotBlank() && it != "*/*" }
            ?.let { runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        // 补扩展名后要再收敛一次：sanitizeIncomingName 的字节预算会被这里追加的扩展名打破（审计 🔵6），
        // 统一在最后一步按 UTF-8 字节截断，保证落盘名不超 NAME_MAX。
        return if (extension == null) sanitized else sanitizeIncomingName("$sanitized.$extension")
    }

    /**
     * 收 [Throwable] 而不是 [Exception]：`Result.onFailure` 的 lambda 参数是 Throwable，
     * 传 Exception 会在编译期报 argument type mismatch。四个调用点传的都是 Exception 子类，
     * 放宽不会影响既有语义。
     */
    private fun friendlyMessage(e: Throwable): String = when (e) {
        is SecurityException -> "没有读取权限（来源应用未授权）"
        is java.io.FileNotFoundException -> "文件不存在或已被移动"
        else -> e.message ?: "接收失败"
    }

    private fun CancellationSignal.throwIfCanceledCompat() {
        if (isCanceled) throw OperationCanceledException()
    }

    private fun moveNoReplace(source: File, destination: File): Boolean = try {
        if (destination.exists()) false else {
            try {
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), destination.toPath())
            }
            true
        }
    } catch (_: Exception) {
        false
    }

    private companion object {
        const val PREFS_NAME = "incoming_view_state"
        const val KEY_PENDING_URI = "pending_uri"
        const val KEY_PENDING_NAME = "pending_name"
        const val KEY_PENDING_MIME = "pending_mime"
        const val KEY_PENDING_SIZE = "pending_size"
        const val KEY_PENDING_TARGET = "pending_target"
        const val KEY_READY_URI = "ready_uri"
        const val KEY_READY_NAME = "ready_name"
        const val KEY_READY_MIME = "ready_mime"
        const val KEY_READY_SIZE = "ready_size"
        /**
         * 中间文件后缀，与 [isPartArtifactOf]（崩溃恢复的解析口径）共用同一个常量：
         * 两处各写一份字面量，改一边忘另一边就会让恢复判定悄悄失效。
         */
        const val PART_SUFFIX = INCOMING_PART_SUFFIX
        const val BUFFER_BYTES = 256 * 1024
        const val REPORT_MS = 200L
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024
        const val MIN_FREE_BYTES = 64L * 1024 * 1024
        const val MAX_EMPTY_READS = 3
        const val MAX_IN_FLIGHT = 2
    }
}
