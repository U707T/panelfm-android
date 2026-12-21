package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.copyTreeNoFollow
import com.u707t.panelfm.core.vfs.deleteTreeNoFollow
import com.u707t.panelfm.core.vfs.isSymlinkNoFollow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * @param recoverable 已进回收站、可还原的项数
 * @param sourceCleanupFailed 副本已保留但源清理不完整的项数
 * @param rejected 归属校验拒绝的项数（回收站目录本身 / 它的祖先 / 它内部的一项），这些项**没有被搬走**
 * @param skippedNoSpace 因回收站所在卷空间不足而没搬的项数（源在不同卷时只能复制）
 * @param firstFailureReason 第一处「没搬走」的原因（含条目名），供 UI 拼进提示；null = 没有可解释的失败
 */
internal data class TrashMoveResult(
    val recoverable: Int,
    val sourceCleanupFailed: Int,
    val rejected: Int = 0,
    val skippedNoSpace: Int = 0,
    val firstFailureReason: String? = null,
)

/**
 * 跨卷搬入回收站前预留的余量：不把目标卷写到最后 1 字节。
 *
 * 64 MB 量级：回收站自己的索引 / sidecar 与并发写入都要空间；预留越小越容易在复制途中撞
 * ENOSPC，那时只能删掉半截副本，用户白等一场还看不到原因。
 */
internal const val TrashMinFreeReserveBytes: Long = 64L * 1024 * 1024

/**
 * 跨卷搬入回收站前的空间预检（纯函数，单测钉住）：`need + reserve > free` → true（跳过这条）。
 *
 * 拿不到可信可用空间（`freeBytes <= 0`；`File.usableSpace` 出错时返回 0）时**不拦**：
 * 宁可试一次，也不要「因为读不到空间就永远删不掉」。与传输引擎的 `spaceCheckOutcome` 同口径。
 */
internal fun trashCopyLacksSpace(
    needBytes: Long,
    freeBytes: Long,
    reserveBytes: Long = TrashMinFreeReserveBytes,
): Boolean = needBytes > 0L && freeBytes > 0L && needBytes + reserveBytes > freeBytes

/**
 * 一个选中项在**进度统计**里的角色（纯数据，单测在 `TrashProgressTest`）。
 *
 * ## 这是防御性加固，不是用户可见缺陷的修复（2026-12-22 复核 R8）
 *
 * `TrashService.moveToTrashDetailed` 是 `internal` API，现有唯一调用方
 * （`BrowserControllerFileOps.deleteSelected`）**已经**先把 `localOnly` / `remoteOnly` 分开，
 * 所以「混合远端项」的入参在 App 里目前不可达。这里改的是 API 自身的语义正确性：
 * 不变量应当是「不论调用方怎么传，进度都自洽」，
 * 否则将来多一个调用点就会把整批 `total` 打成 -1（旧实现：远端项没有本地路径 → 异常吞成 null）。
 */
internal sealed interface TrashItemCount {
    /** local 项：预枚举到的条目数（文件 / 目录 / 链接各算 1，与搬运口径一致）。 */
    data class Local(val entries: Int) : TrashItemCount

    /** local 项但枚举失败（路径不存在 / 权限 / IO 错）：整批 `total` 退回 -1。 */
    data object LocalUnknown : TrashItemCount

    /** 远端项：没有本地路径，**不参与**条目统计（由调用方单独直接删除）。 */
    data object Remote : TrashItemCount
}

/**
 * 本批进度总量（纯函数，单测钉住三件事）：
 *  1. 只累加 local 项的条目数；
 *  2. 任一 local 项枚举失败 → -1（既有语义：不假装知道总量）；
 *  3. 全批都是远端项 / 空批 → 0（UI 的 `busyFraction` 对 `total <= 0` 走不定进度，等价于未知）。
 *
 * 配套不变量：`done` 只在 local 项上推进，因此恒有 `done <= total`（见 [progressNameOf] 的用法与
 * `moveToTrashDetailed` 里远端项的处理）。远端项既不进 `total` 也不进 `done`。
 */
internal fun trashProgressTotal(items: List<TrashItemCount>): Int {
    if (items.any { it is TrashItemCount.LocalUnknown }) return -1
    return items.sumOf { (it as? TrashItemCount.Local)?.entries ?: 0 }
}

/**
 * 进度文案里的名字：远端项明确标出来（"远端项，不参与条目统计"），
 * 否则用户看到「已处理 3 项 / 共 5000」时无法理解为什么这个选中项没有计入。
 *
 * ⚠️ 远端项**不推进** `done`（2026-12-22 复核 R7）：它不在 `total` 里，推进 `done` 会让
 * `done > total` —— 远端项排在前面时进度条先到 100%，然后还在继续搬东西。
 */
internal fun progressNameOf(uri: VfsUri, remoteCount: Int): String =
    if (uri.scheme == "local") {
        uri.name
    } else if (remoteCount > 1) {
        "${uri.name}（远端项，本批共 $remoteCount 项不参与条目统计）"
    } else {
        "${uri.name}（远端项，不参与条目统计）"
    }

/** 还原的真实结果：UI 需要区分「副本已经没了」和「原位置写不进去」。 */
internal enum class TrashRestoreOutcome {
    RESTORED,
    /** 回收站里的副本已不存在（索引里的死条目）。 */
    PAYLOAD_MISSING,
    /** 原位置不可创建 / 不可写，或移动失败。 */
    TARGET_UNWRITABLE,
    /** 文件已还原，但索引写失败且已回滚。 */
    INDEX_FAILED,
    /**
     * 文件已还原到原位置，但**回收站里的副本没能删掉**（跨卷复制成功、删源失败）。
     *
     * 与 [TARGET_UNWRITABLE] 严格分开：文件确实回来了，只是回收站里多留了一份；
     * 混用会让用户以为还原失败、反复点击，反而在原位置堆出「名称 (1)」（审计 🟡）。
     */
    RESTORED_SOURCE_REMAINS,
}

// 注：跨卷搬入回收站的「先发布可还原副本、再删源」顺序原先由一个小工具函数表达；
// 现在它内联在 moveToTrashDetailed 里（删源那半必须逐条目可取消，见 deleteTreeProgress）。
// 语义不变：发布失败 → 删掉半截副本、绝不删源。
/**
* 本地回收站：删除的本地文件/目录先进 `files/trash/`，可还原或彻底删除。
* 索引是 `files/trash/index.json`（不依赖数据库，避免破坏性迁移）。
*/
class TrashService(
    private val appDirs: AppDirs,
    /**
     * 把 `local://` URI 映射成文件系统绝对路径。
     *
     * 生产传 `LocalVfs::absolutePath`（见 `AppContainer`）；这里收成函数是为了让本类不依赖
     * Android 版 `LocalVfs`（它 import `android.os.StatFs` / `android.system.Os`，纯 JVM 单测
     * 构造不出来）—— 于是回收站的进度 / 取消 / 回滚语义可以在本机用真实文件系统跑用例。
     */
    private val absolutePathOf: (VfsUri) -> String,
) {

    data class Entry(
        val id: String,
        val name: String,
        val originalPath: String,
        val trashName: String,
        val size: Long,
        val deletedAt: Long,
        val isDirectory: Boolean,
    )

    private val dir: File get() = File(appDirs.trashDir).apply { mkdirs() }
    private val indexFile: File get() = File(dir, "index.json")
    private val metadataDir: File get() = File(dir, ".entries").apply { mkdirs() }

    private fun json(entry: Entry): JSONObject = JSONObject().apply {
        put("id", entry.id); put("name", entry.name); put("originalPath", entry.originalPath)
        put("trashName", entry.trashName); put("size", entry.size); put("deletedAt", entry.deletedAt)
        put("isDirectory", entry.isDirectory)
    }

    private fun parseEntry(o: JSONObject): Entry? {
        val trashName = o.optString("trashName")
        // 索引/sidecar 不得把回收站操作引到目录外。
        if (trashName.isBlank() || trashName == "." || trashName == ".." || trashName.contains('/') || trashName.contains('\\')) return null
        return Entry(o.optString("id"), o.optString("name"), o.optString("originalPath"), trashName,
            o.optLong("size", 0L), o.optLong("deletedAt", 0L), o.optBoolean("isDirectory", false))
    }

    /** 先存恢复路径，再移动文件。进程死在移动与总索引落盘之间，sidecar 仍能找回。 */
    private fun saveMetadata(entry: Entry, pending: Boolean): Boolean {
        val target = File(metadataDir, entry.trashName + ".json")
        val tmp = File(metadataDir, entry.trashName + ".json.tmp")
        return runCatching {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(json(entry).apply { put("pending", pending) }.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        }.onFailure { runCatching { tmp.delete() } }.getOrDefault(false)
    }

    /** 不跟随链接，按实际叶文件求和；目录 inode 长度不能当作目录容量。 */
    private fun diskBytes(file: File): Long {
        var total = 0L
        Files.walk(file.toPath()).use { paths ->
            paths.forEach { path ->
                if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    val size = Files.size(path)
                    total = if (Long.MAX_VALUE - total < size) Long.MAX_VALUE else total + size
                }
            }
        }
        return total
    }

    /**
     * 索引读-改-写互斥（第 8 批 🟡1）：
     * `moveToTrash / restore / purge / purgeAll` 都是「读索引 → 改文件/条目 → 写索引」的三段式，
     * 旧实现没有跨段互斥，两个并行操作（例如大文件移入回收站的同时在回收站里清空）
     * 各按旧快照回写，后写的会覆盖先写的 —— 索引丢条目 = 文件在盘上却在回收站列表里消失。
     */
    private val indexMutex = kotlinx.coroutines.sync.Mutex()

    /** 上一次列表里发现多少个死条目（payload 已不在）；只在数量变化时记一条日志，避免刷屏。 */
    @Volatile
    private var lastDeadEntries = 0

    @Synchronized
    fun list(): List<Entry> {
        val arr = runCatching { JSONArray(indexFile.readText()) }.getOrDefault(JSONArray())
        val out = LinkedHashMap<String, Entry>()
        var dead = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val entry = parseEntry(o) ?: continue
            // 索引条目同样要校验 payload（审计 🟡4）：purge 先删文件再写索引、save 失败都会留下死条目。
            // 死条目不能进列表 —— 旧实现原样返回，用户点还原永远失败、文案却说是「原位置不可写」。
            // 这里只跳过并计数，下一次任意 save() 会按 list() 的结果把它从索引里摘掉。
            if (!payloadExists(File(dir, entry.trashName))) {
                dead++
                continue
            }
            out[entry.trashName] = entry
        }
        metadataDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { file ->
            runCatching {
                val o = JSONObject(file.readText())
                val entry = parseEntry(o) ?: return@runCatching
                val payload = File(dir, entry.trashName)
                // 未完成的跨卷复制仍有源文件，不能把半截副本当成已删除条目。
                // 存在性判断必须含断链符号链接：`exists()` 跟随链接，断链的 payload 会判成不存在，
                // 于是一条真实条目被藏起来、之后被 save() 连 sidecar 一起删成永久孤儿（审计 🟡2）。
                val complete = !o.optBoolean("pending", true) || !File(entry.originalPath).exists()
                if (payloadExists(payload) && complete) out.putIfAbsent(entry.trashName, entry)
            }
        }
        if (dead != lastDeadEntries) {
            lastDeadEntries = dead
            if (dead > 0) Logx.w("TrashService", "skipped $dead trash entr(y/ies) whose payload is gone")
        }
        return out.values.map { entry ->
            val payload = File(dir, entry.trashName)
            // 目录容量优先用索引里记的值：list() 在索引锁内被反复调用（move/restore/purge/UI），
            // 每次都对整棵树 Files.walk 太贵。只有旧索引没记过容量时才现场统计。
            if (entry.isDirectory && payload.isDirectory && entry.size <= 0L) {
                entry.copy(size = runCatching { diskBytes(payload) }.getOrDefault(0L))
            } else entry
        }.sortedByDescending { it.deletedAt }
    }

    /** payload 是否存在：**不跟随**符号链接，断链条目也算存在。 */
    private fun payloadExists(file: File): Boolean = file.exists() || file.isSymlinkNoFollow()

    private fun save(entries: List<Entry>): Boolean {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("name", e.name)
                    put("originalPath", e.originalPath)
                    put("trashName", e.trashName)
                    put("size", e.size)
                    put("deletedAt", e.deletedAt)
                    put("isDirectory", e.isDirectory)
                }
            )
        }
        // 原子写：先写 index.json.tmp 再改名。
        // 旧实现直接 writeText：进程在写一半时被杀 → index.json 变成半截 JSON，
        // 下次启动 list() 解析失败会返回空表 —— 用户会看到「回收站空了」（文件其实还在盘上）。
        val tmp = File(dir, "index.json.tmp")
        return runCatching {
            tmp.writeText(arr.toString())
            try {
                Files.move(
                    tmp.toPath(), indexFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            val retained = entries.map { it.trashName }.toSet()
            metadataDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { meta ->
                val name = meta.name.removeSuffix(".json")
                // 断链符号链接也算「回收站里还有东西」：旧实现用 exists() 判断，删掉断链后
                // 任何一次 save() 都会把它的 sidecar 一起删掉 → payload 变成不显示、不计费、不清理的孤儿。
                if (name !in retained && !payloadExists(File(dir, name))) runCatching { meta.delete() }
            }
            true
        }.onFailure {
            runCatching { tmp.delete() }
        }.getOrDefault(false)
    }

    /** Compatibility count API: counts complete, recoverable trash payloads. */
    suspend fun moveToTrash(uris: List<VfsUri>): Int = moveToTrashDetailed(uris).recoverable

    /**
     * 把选中项移入回收站（跨卷时复制 + 删源）。
     *
     * @param onProgress 逐条目进度：`done` = 已处理条目数（文件 / 目录 / 链接各算 1），
     *   `total` = 开始前预枚举的**本批 local 项**条目总数（2026-12-22 审计 🔵：远端项不参与统计，
     *   否则混一个远端项就会把整批打成未知）；**local 项**枚举失败时为 **-1**
     *   （调用方退化成「已处理 N 项」），`name` = 当前条目名（远端项会带上「不参与条目统计」的标注）。
     *   回调在 IO 线程上、每个条目最多一次；它**不是**取消点
     *   （真正的取消检查在下面每个条目前的 `ensureActive()`），但调用方在里面抛
     *   `CancellationException`（例如 `BusyReporter.report` 的 `ensureActive`）也会安全地取消整批。
     *
     * 取消语义（审计 🟡）：已完成（同卷 rename 成功 / 跨卷副本已发布）的条目会在抛出前
     * **先把索引落盘**，避免「文件既不在原处、也不在回收站列表里」；正在复制中的那一条
     * （尚未发布）会把半截副本与 pending sidecar 一起清掉（源文件未动 = 这次删除没发生）。
     */
    internal suspend fun moveToTrashDetailed(
        uris: List<VfsUri>,
        onProgress: (done: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): TrashMoveResult = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            val entries = list().toMutableList()
            val pending = ArrayList<Entry>()
            val renamedPairs = ArrayList<Pair<File, File>>()
            val copiedEntries = ArrayList<Entry>()
            var cleanupFailed = 0
            var rejected = 0
            var skippedNoSpace = 0
            var firstFailureReason: String? = null
            fun noteFailure(reason: String) {
                if (firstFailureReason == null) firstFailureReason = reason
                Logx.w("TrashService", reason)
            }

            // 逐条目进度：先按选中项预枚举条目数（几万条目的跨卷删除以前进度条完全不动）。
            //
            // 2026-12-22 审计 🔵：**只统计本批 local 项**。旧实现对传入的每一项都调
            // `absolutePathOf(uri)`，远端项没有本地路径、异常被吞成 null，于是「本地 5000 个条目 +
            // 1 个远端项」整批 total 被打成 -1 —— 明明本地这边完全可枚举，进度条却只能显示
            // 「已处理 N 项」。远端项单独计数（[remoteCount]），并在进度文案里区分开。
            // 既有语义保持不变：**local 项**枚举失败时仍退回 -1（不假装知道总量）。
            val itemCounts = uris.map { uri ->
                if (uri.scheme != "local") {
                    TrashItemCount.Remote
                } else {
                    runCatching { countEntriesNoFollow(File(absolutePathOf(uri))) }.getOrNull()
                        ?.let { TrashItemCount.Local(it) }
                        ?: TrashItemCount.LocalUnknown
                }
            }
            val total = trashProgressTotal(itemCounts)
            val remoteCount = itemCounts.count { it is TrashItemCount.Remote }
            var done = 0
            var itemCount = 0
            fun report(name: String) = onProgress(done, total, name)
            // 首帧就报一次（慢速枚举 / 大目录的第一个条目可能好几秒），名字取第一个选中项
            report(uris.firstOrNull()?.let { progressNameOf(it, remoteCount) } ?: "")

            try {
                uris.forEachIndexed { index, uri ->
                    // 取消点③：每个选中项开始前（① 在复制/删除的逐条目循环里，② 在 indexMutex 之外由调用方保证）
                    currentCoroutineContext().ensureActive()
                    itemCount = (itemCounts[index] as? TrashItemCount.Local)?.entries ?: 0
                    // 这一条最终没能搬（跳过 / 拒绝 / 失败）时，也要把它的条目数记进 done，
                    // 否则进度条永远差一截，看起来像卡住。
                    fun advanceAll(name: String) {
                        // itemCount = 0 只在「枚举失败（total=-1）」或空目录时出现：
                        // 至少推进 1，让 UI 的「已处理 N 项」还在动。
                        done += if (itemCount > 0) itemCount else 1
                        report(name)
                    }
                    // 远端项：**不推进 done**（2026-12-22 复核 R7）。
                    // 它不在 total 里（见 itemCounts），推进 done 会造成 done > total ——
                    // 远端项排在前面时进度条先到 100% 然后还在继续搬（正是 R7 报的现象）。
                    // 只更新文案，让用户知道这一项已经处理完。
                    if (uri.scheme != "local") {
                        return@forEachIndexed report(progressNameOf(uri, remoteCount))
                    }
                    val originalPath = absolutePathOf(uri)
                    val src = File(originalPath)
                    if (!src.exists() && !src.isSymlinkNoFollow()) return@forEachIndexed advanceAll(src.name)
                    // 归属校验（审计 🔴1）：删回收站目录本身、它的祖先、或它内部的一项时不能搬。
                    // 旧实现直接往下走：`renameTo` 把目录搬进自己的子树必然失败，于是退化成
                    // copyTreeNoFollow（FileTrees 里**没有**包含性护栏，只有 copyThenDeleteNoFollow 有），
                    // 逐层把副本拷进副本直到路径超长/分区写满；万一"成功"，
                    // deleteTreeNoFollow(src) 又会把刚写出的 src/trash/<uuid> 一起删掉，
                    // 索引里留下指向已不存在 payload 的条目。护栏放在这里，不动 vfs-api。
                    if (isInTrashScope(src)) {
                        rejected++
                        Logx.w("TrashService", "refused to trash an entry that contains or is inside the trash directory")
                        return@forEachIndexed advanceAll(src.name)
                    }
                    val trashName = "${System.currentTimeMillis()}-${java.util.UUID.randomUUID()}"
                    val dest = File(dir, trashName)
                    val entry = Entry(
                        id = trashName, name = src.name, originalPath = originalPath, trashName = trashName,
                        // 量容量失败不该中断整批（审计 🟡3）：旧实现裸调 diskBytes，遍历中遇到并发删除
                        // 或不可读目录会抛异常穿出 withLock，排在后面的选中项全部不处理。
                        size = runCatching { diskBytes(src) }
                            .onFailure { Logx.w("TrashService", "size probe failed: ${it.javaClass.simpleName}") }
                            .getOrDefault(0L),
                        deletedAt = System.currentTimeMillis(),
                        // 不跟随链接：链接本身按文件处理（v2.7.6，审计 🔵2）
                        isDirectory = src.isDirectory && !src.isSymlinkNoFollow(),
                    )
                    // 已发布 = 源文件已经不在了（rename 成功）或副本已完整落盘（pending=false）。
                    // 取消时据此决定「保留可还原副本」还是「丢掉半截副本」。
                    var published = false
                    try {
                        if (!saveMetadata(entry, pending = true)) return@forEachIndexed advanceAll(src.name)

                        if (runCatching { src.renameTo(dest) }.getOrDefault(false)) {
                            // Source is already gone, so the pending marker itself is sufficient crash recovery.
                            saveMetadata(entry, pending = false)
                            published = true
                            pending += entry
                            renamedPairs += src to dest
                            return@forEachIndexed advanceAll(src.name)
                        }

                        // 跨卷只能复制（`/sdcard` → `files/trash` 基本必走这条）：先看回收站所在卷还有没有
                        // 空间。旧实现直接开拷 → 把 /data 写到 ENOSPC，最后只报「已移入回收站 0 项」，
                        // 用户既不知道原因、也不知道是哪一项（审计 🟡）。
                        if (trashCopyLacksSpace(entry.size, dir.usableSpace)) {
                            // 还没写出任何 payload：把刚建的 pending sidecar 一起收掉，语义 = 这条没删
                            runCatching { File(metadataDir, "$trashName.json").delete() }
                            skippedNoSpace++
                            noteFailure(
                                "空间不足：${src.name}（需要 ${Fmt.size(entry.size)}，回收站所在卷剩余 ${Fmt.size(dir.usableSpace)}）",
                            )
                            return@forEachIndexed advanceAll(src.name)
                        }

                        // 复制阶段按「已写出的条目」推进 done（见 copyTreeProgress 的回调）。
                        // 同卷 rename 路径没有逐条目回调，所以要在收尾补上本条的条目数 ——
                        // 否则成功删除的项从不增加 done，进度条只会在跳过/失败时才动
                        // （v2.10.1 CI 用「取消落在下一条目」的用例抓到这一点）。
                        val doneBeforeCopy = done
                        val copied = copyTreeProgress(src, dest) { copiedEntry ->
                            done++
                            report(copiedEntry.name)
                        }
                        if (!copied) {
                            runCatching { dest.deleteTreeNoFollow() }
                            runCatching { File(metadataDir, "$trashName.json").delete() }
                            noteFailure("移入回收站失败：${src.name}（复制未完成，源文件未改动）")
                            return@forEachIndexed advanceAll(src.name)
                        }
                        // Publish the complete copy before deleting any source child. If deletion is partial,
                        // the intact payload remains visible and can be restored without overwriting the source.
                        //
                        // 顺序必须是「先发布、再删源」（旧实现抽成小工具函数，这里内联），因为删源那段
                        // 也必须逐条目可取消：跨卷移动的第二遍（删源）同样可能扫几万条目，
                        // 用不可取消的 deleteTreeNoFollow 会让「取消」干等这一阶段跑完。
                        if (!saveMetadata(entry, pending = false)) {
                            runCatching { dest.deleteTreeNoFollow() }
                            runCatching { File(metadataDir, "$trashName.json").delete() }
                            noteFailure("移入回收站失败：${src.name}（索引标记写入失败，源文件未改动）")
                            return@forEachIndexed advanceAll(src.name)
                        }
                        // ⚠️ 顺序关键：sidecar 一旦标成 pending=false，副本就是**可还原的完整副本**。
                        // 从这里开始即使被取消也绝不能删副本（否则「源已删一半 + 副本被我删掉」= 数据丢失）。
                        // 所以先记进 pending / copiedEntries，再去做可取消的删源。
                        published = true
                        pending += entry
                        copiedEntries += entry
                        if (!deleteTreeProgress(src)) {
                            // 副本完整可还原，只是原处可能留了残余：计数给 UI，不删副本
                            cleanupFailed++
                        }
                        val copiedChildren = done - doneBeforeCopy
                        done += if (itemCount > 0) (itemCount - copiedChildren).coerceAtLeast(0) else 1
                        report(src.name)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        if (!published) {
                            // 未发布：源文件没动过，把半截副本与 pending sidecar 一起丢掉，
                            // 等价于「这次删除没发生」（清理本身不可取消，否则会留半截）。
                            withContext(NonCancellable) {
                                runCatching { dest.deleteTreeNoFollow() }
                                runCatching { File(metadataDir, "$trashName.json").delete() }
                            }
                        }
                        throw e
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 取消前必须先把「已完成」的条目写进索引：它们的源文件已经不在了，
                // 只靠 sidecar 恢复虽然可行，但用户此刻打开回收站会看不到它们（列表走索引+sidecar 合并，
                // 而 save() 一旦在别处发生就会按索引重写）。先落盘再抛，界限最小。
                if (pending.isNotEmpty() && !save(entries + pending)) {
                    Logx.w("TrashService", "cancel: index save failed; ${pending.size} payload(s) rely on sidecars")
                }
                throw e
            }

            if (pending.isEmpty()) {
                return@withLock TrashMoveResult(0, cleanupFailed, rejected, skippedNoSpace, firstFailureReason)
            }

            if (save(entries + pending)) {
                TrashMoveResult(pending.size, cleanupFailed, rejected, skippedNoSpace, firstFailureReason)
            } else {
                // Keep copied complete payloads: their completed sidecars make them recoverable even
                // when index.json cannot be written. Only roll back same-volume renames.
                var renameRollbackFailed = 0
                renamedPairs.asReversed().forEach { (src, dest) ->
                    val restored = runCatching { dest.renameTo(src) }.getOrDefault(false) || moveFile(dest, src)
                    if (!restored) renameRollbackFailed++
                }
                Logx.e("TrashService", "index save failed; retained ${copiedEntries.size} recoverable copied payload(s)")
                TrashMoveResult(
                    copiedEntries.size + renameRollbackFailed,
                    cleanupFailed,
                    rejected,
                    skippedNoSpace,
                    firstFailureReason ?: "索引写入失败，已回滚同卷移动",
                )
            }
        }
    }

    /**
     * 预枚举条目数（含自身，**不跟随**链接）；失败 → null（调用方按「总量未知」处理）。
     *
     * 用一遍 `Files.walk` 换一个可信的进度分母：目录里的条目数只有真的走一遍才知道，
     * 而几万条目的删除**没有分母**时进度条只能一直转圈。
     */
    private fun countEntriesNoFollow(root: File): Int? = runCatching {
        Files.walk(root.toPath()).use { paths -> paths.count().toInt() }
    }.getOrNull()

    /**
     * 不跟随链接的递归复制 + 逐条目进度 / 取消点。
     *
     * 语义与 [copyTreeNoFollow] 完全一致（链接按链接复制、目录合并、普通文件校验字节数）：
     * 叶子仍交给 FileTrees 那一份实现，避免两处语义分叉；这里只把**递归**搬出来，
     * 因为跨卷搬运几万条目需要在每个条目上响应取消并上报进度。
     */
    private suspend fun copyTreeProgress(src: File, dest: File, onEntry: suspend (File) -> Unit): Boolean {
        // 取消点①：逐条目（不是逐块）—— 用户点「取消」后最迟一个条目就停
        currentCoroutineContext().ensureActive()
        if (src.isSymlinkNoFollow() || !src.isDirectory) {
            if (!src.copyTreeNoFollow(dest, overwrite = false)) return false
            onEntry(src)
            return true
        }
        if (!dest.isDirectory && !dest.mkdirs()) return false
        onEntry(src)
        val children = src.listFiles() ?: return false
        for (child in children) {
            if (!copyTreeProgress(child, File(dest, child.name), onEntry)) return false
        }
        return true
    }

    /** 不跟随链接的递归删除 + 逐条目取消点（语义同 [deleteTreeNoFollow]）。 */
    private suspend fun deleteTreeProgress(root: File): Boolean {
        currentCoroutineContext().ensureActive()
        if (!root.isSymlinkNoFollow() && root.isDirectory) {
            val children = root.listFiles() ?: return false
            for (child in children) if (!deleteTreeProgress(child)) return false
        }
        return root.delete() || (!root.exists() && !root.isSymlinkNoFollow())
    }

    /**
     * `src` 与回收站目录有包含关系：就是回收站目录 / 是它的祖先 / 位于它内部。
     *
     * 用 canonical 路径比较，`files/trash`、`files`（回收站的祖先）、`files/trash/<uuid>`
     * 三种「腾空间」时最常被选中的目标都会命中。链接按链接解析后的位置比较：
     * 指向回收站的链接也算命中，宁可拒绝并提示，也不让递归复制把回收站写爆。
     *
     * **fail-closed**：canonical 解析失败时返回 true（拒绝这次删除）。解析不出真实路径就
     * 无法证明它不与回收站重叠，而判断错误的代价是「把副本拷进副本直到分区写满」；
     * 拒绝只让这一次删除失败并留一条日志，用户可看到并重试。
     */
    private fun isInTrashScope(src: File): Boolean {
        val root = runCatching { dir.canonicalFile.toPath() }.getOrElse {
            Logx.w("TrashService", "cannot resolve trash dir; refusing move: ${it.javaClass.simpleName}")
            return true
        }
        val own = runCatching { src.canonicalFile.toPath() }.getOrElse {
            Logx.w("TrashService", "cannot resolve source path; refusing move: ${it.javaClass.simpleName}")
            return true
        }
        return own.startsWith(root) || root.startsWith(own)
    }

    /**
     * 同卷 rename / 跨卷复制+删除的通用移动（第 8 批 🟡1：正反向共用，
     * 旧实现的回滚路径只有 renameTo，跨卷时静默失败）。
     *
     * 只关心「成没成」的调用点（索引回滚）用它；需要区分「复制成功但源没删掉」的调用点
     * 用 [moveFileDetailed]（还原路径必须能报出这件事，见 [TrashRestoreOutcome.RESTORED_SOURCE_REMAINS]）。
     */
    private fun moveFile(from: File, to: File): Boolean =
        moveFileDetailed(from, to).let { it != MoveOutcome.FAILED && it != MoveOutcome.COPIED_SOURCE_REMAINS }

    /** 一次移动的真实结局。 */
    private enum class MoveOutcome {
        /** 同卷 rename：源已消失。 */
        RENAMED,

        /** 跨卷复制 + 删源都成功。 */
        COPIED_SOURCE_REMOVED,

        /** 跨卷复制成功，但源（回收站里的副本）没能删掉 —— 目标可用、源仍在。 */
        COPIED_SOURCE_REMAINS,

        /** 复制失败（可能已写出半截目标）：源未动。 */
        FAILED,
    }

    private fun moveFileDetailed(from: File, to: File): MoveOutcome {
        if (runCatching { from.renameTo(to) }.getOrDefault(false)) return MoveOutcome.RENAMED
        return when (
            runCatching { com.u707t.panelfm.core.vfs.copyThenDeleteNoFollow(from, to) }
                .getOrDefault(com.u707t.panelfm.core.vfs.CopyMoveResult.NOT_COPIED)
        ) {
            com.u707t.panelfm.core.vfs.CopyMoveResult.NOT_COPIED -> MoveOutcome.FAILED
            com.u707t.panelfm.core.vfs.CopyMoveResult.SOURCE_REMOVED -> MoveOutcome.COPIED_SOURCE_REMOVED
            com.u707t.panelfm.core.vfs.CopyMoveResult.SOURCE_REMAINS -> MoveOutcome.COPIED_SOURCE_REMAINS
        }
    }

    /**
     * 复制失败后清掉**已经写出的半截目标**（审计 🟡）。
     *
     * 旧实现失败就直接返回 false：原位置留下一个不完整的同名文件，用户再点「还原」只能
     * 生成「名称 (1)」，两份都不完整。
     *
     * 安全护栏：目标等于源、或位于源内部时**绝不删**（`copyThenDeleteNoFollow` 也会以
     * NOT_COPIED 拒绝这种输入；误删源等于把回收站里唯一一份删掉）。
     */
    private fun cleanupFailedTarget(from: File, to: File) {
        val srcPath = runCatching { from.canonicalFile.toPath() }.getOrNull() ?: return
        val dstPath = runCatching { to.canonicalFile.toPath() }.getOrNull() ?: return
        if (dstPath == srcPath || dstPath.startsWith(srcPath)) {
            Logx.w("TrashService", "restore copy failed; refusing to clean a target inside the source")
            return
        }
        runCatching { to.deleteTreeNoFollow() }
            .onFailure { Logx.w("TrashService", "restore cleanup failed: ${it.javaClass.simpleName}") }
    }

    /**
     * 兼容布尔接口：文件**回到原位置**即为 true。
     *
     * 包含 [TrashRestoreOutcome.RESTORED_SOURCE_REMAINS]（还原成功，但回收站里的副本没删掉）——
     * 那是清理问题，不是还原失败。需要区分时用 [restoreResult]。
     */
    suspend fun restore(entry: Entry): Boolean = when (restoreResult(entry)) {
        TrashRestoreOutcome.RESTORED, TrashRestoreOutcome.RESTORED_SOURCE_REMAINS -> true
        else -> false
    }

    /**
     * 还原一条回收站条目，并返回真实结果。
     *
     * 旧实现只返回 false，UI 只好写死「还原失败：原位置不可写」——
     * 而最常见的原因其实是「副本已经不存在」（索引死条目，见 [list]），永远不可能成功。
     * 需要准确文案的调用方改用本方法并按 [TrashRestoreOutcome] 分支。
     */
    internal suspend fun restoreResult(entry: Entry): TrashRestoreOutcome = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            val src = File(dir, entry.trashName)
            // 副本已不存在（含断链符号链接判为存在）→ 与「原位置不可写」区分开。
            if (!payloadExists(src)) return@withLock TrashRestoreOutcome.PAYLOAD_MISSING
            var dest = File(entry.originalPath)
            dest.parentFile?.mkdirs()
            // 原位置已有同名文件时**不要覆盖**（旧实现会先删掉再还原，等于静默销毁用户数据）；
            // 改为还原成「name (1).ext」保留两者
            if (dest.exists() || dest.isSymlinkNoFollow()) dest = uniqueSibling(dest)
            val moved = moveFileDetailed(src, dest)
            if (moved == MoveOutcome.FAILED) {
                // 复制分支失败时可能已经写出半截目标：必须先清掉再报错，
                // 否则原位置留着不完整的同名文件，用户重试只能得到「名称 (1)」（审计 🟡）。
                cleanupFailedTarget(src, dest)
                return@withLock TrashRestoreOutcome.TARGET_UNWRITABLE
            }
            val remaining = list().filterNot { it.id == entry.id }
            if (save(remaining)) {
                return@withLock when (moved) {
                    // 副本仍在回收站：文件已回来，但那份多余副本要如实告诉用户
                    MoveOutcome.COPIED_SOURCE_REMAINS -> TrashRestoreOutcome.RESTORED_SOURCE_REMAINS
                    else -> TrashRestoreOutcome.RESTORED
                }
            }
            // 索引落盘失败：把已还原的文件放回回收站，避免出现「文件已离开但索引仍指向旧位置」。
            // 副本仍在回收站时无需回滚：索引与磁盘本来就一致（两处都有这份内容）。
            if (moved == MoveOutcome.COPIED_SOURCE_REMAINS) {
                Logx.w("TrashService", "restore index failed; trash copy still present: ${entry.name}")
            } else if (!moveFile(dest, src)) {
                Logx.e("TrashService", "restore index failed and rollback failed: ${entry.name}")
            }
            TrashRestoreOutcome.INDEX_FAILED
        }
    }

    /** 为还原生成一个不冲突的兄弟文件名（name (1).ext） */
    private fun uniqueSibling(file: File): File {
        val parent = file.parentFile ?: return file
        val name = file.name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (i < 1000) {
            val candidate = File(parent, "$base ($i)$ext")
            if (!candidate.exists() && !candidate.isSymlinkNoFollow()) return candidate
            i++
        }
        return File(parent, "$base (${System.currentTimeMillis()})$ext")
    }

    /**
     * 彻底删除一条回收站条目。
     *
     * v2.7.6（审计 🟡11）：返回真实结果，UI 不再无条件提示「已彻底删除」。
     *
     * @return true = 条目已从回收站索引移除（文件删除成功，或盘上本来就不存在）；
     *         false = 文件删不掉（权限 / 占用）或索引写失败，条目仍留在回收站。
     */
    suspend fun purge(entry: Entry): Boolean = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            when (removeEntryFile(entry)) {
                Removal.FAILED -> {
                    Logx.w("TrashService", "purge failed: ${entry.name}")
                    false
                }
                // DELETED / MISSING 都要把条目从索引摘掉：MISSING 是「盘上已经没了」的死条目，
                // 旧实现只在删除成功时更新索引 → 死条目永远留在列表里、还占着容量统计。
                else -> if (!save(list().filterNot { it.id == entry.id })) {
                    Logx.w("TrashService", "purge index update failed: ${entry.name}")
                    false
                } else {
                    true
                }
            }
        }
    }

    /**
     * 清空回收站。
     *
     * @return 仍留在回收站、没能删掉的条目数；`-1` = 索引写入失败（列表可能与磁盘不一致）。
     */
    suspend fun purgeAll(): Int = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            // 只保留「真的删不掉」的（权限 / 占用）；已经不存在的条目直接摘掉
            val remaining = list().filter { removeEntryFile(it) == Removal.FAILED }
            if (!save(remaining)) {
                Logx.w("TrashService", "purgeAll index update failed")
                -1
            } else {
                remaining.size
            }
        }
    }

    /**
     * 自动清理：先按时间（[retentionDays] > 0），再按容量（[maxBytes] > 0，最旧优先）。
     *
     * 与手动 purge 共用同一把锁：清理过程中用户新删的条目不会被旧快照覆盖。
     * 返回 (删除数量, 释放字节)。
     *
     * 索引里已经对不上磁盘的「死条目」会顺手摘掉（不计入删除数），避免列表与容量长期虚高。
     */
    suspend fun autoPurge(retentionDays: Int, maxBytes: Long, now: Long = System.currentTimeMillis()): Pair<Int, Long> =
        withContext(Dispatchers.IO) {
            if (retentionDays <= 0 && maxBytes <= 0) return@withContext 0 to 0L
            indexMutex.withLock {
                val entries = list()
                if (entries.isEmpty()) return@withLock 0 to 0L
                val keep = ArrayList<Entry>(entries.size)
                var removed = 0
                var dropped = 0
                var freed = 0L
                val cutoff = if (retentionDays > 0) now - retentionDays * 24L * 60 * 60 * 1000 else Long.MIN_VALUE
                // 1) 按时间
                entries.forEach { e ->
                    if (e.deletedAt !in 1..cutoff) {
                        keep += e
                        return@forEach
                    }
                    when (removeEntryFile(e)) {
                        Removal.DELETED -> {
                            removed++
                            freed += e.size.coerceAtLeast(0)
                        }
                        // 盘上已经没了：从索引摘掉（不计数、不计释放空间）
                        Removal.MISSING -> dropped++
                        Removal.FAILED -> keep += e
                    }
                }
                // 2) 按容量（最旧优先）
                if (maxBytes > 0) {
                    var total = keep.sumOf { it.size.coerceAtLeast(0) }
                    if (total > maxBytes) {
                        // 最旧优先删，直到回到上限以内
                        val victims = mutableSetOf<String>()
                        for (e in keep.sortedBy { it.deletedAt }) {
                            if (total <= maxBytes) break
                            val size = e.size.coerceAtLeast(0)
                            when (removeEntryFile(e)) {
                                Removal.DELETED -> {
                                    victims += e.id
                                    total -= size
                                    freed += size
                                    removed++
                                }
                                Removal.MISSING -> {
                                    // 死条目：也要从容量里扣掉，否则它会一直占着名额
                                    victims += e.id
                                    total -= size
                                    dropped++
                                }
                                Removal.FAILED -> Unit
                            }
                        }
                        keep.removeAll { it.id in victims }
                    }
                }
                if ((removed > 0 || dropped > 0) && !save(keep)) {
                    Logx.w("TrashService", "autoPurge index save failed (removed=$removed dropped=$dropped)")
                }
                removed to freed
            }
        }

    /** 删除结果：真的删掉了 / 盘上本来就没有（死条目）/ 删不掉（权限、占用） */
    private enum class Removal { DELETED, MISSING, FAILED }

    /**
     * 删除一个回收站条目对应的磁盘文件。
     *
     * 必须区分「已经不存在」和「删不掉」：前者是索引里的死条目（要摘掉，否则容量统计永远偏高），
     * 后者要保留索引，下次再试。
     */
    private fun removeEntryFile(entry: Entry): Removal = runCatching {
        val file = File(dir, entry.trashName)
        when {
            !file.exists() && !file.isSymlinkNoFollow() -> Removal.MISSING
            file.deleteTreeNoFollow() -> Removal.DELETED
            else -> Removal.FAILED
        }
    }.getOrDefault(Removal.FAILED)

    fun describe(entry: Entry): String = "${entry.name} · ${Fmt.size(entry.size)}"
}
