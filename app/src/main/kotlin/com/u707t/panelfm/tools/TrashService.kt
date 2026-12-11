package com.u707t.panelfm.tools

import com.u707t.panelfm.core.common.AppDirs
import com.u707t.panelfm.core.common.Fmt
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.vfs.VfsUri
import com.u707t.panelfm.core.vfs.copyTreeNoFollow
import com.u707t.panelfm.core.vfs.deleteTreeNoFollow
import com.u707t.panelfm.core.vfs.isSymlinkNoFollow
import com.u707t.panelfm.core.vfs.local.LocalVfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A copied payload is recoverable before source cleanup starts. */
internal enum class TrashCopyFinish { NOT_PUBLISHED, SOURCE_REMOVED, SOURCE_CLEANUP_FAILED }

/**
 * @param recoverable 已进回收站、可还原的项数
 * @param sourceCleanupFailed 副本已保留但源清理不完整的项数
 * @param rejected 归属校验拒绝的项数（回收站目录本身 / 它的祖先 / 它内部的一项），这些项**没有被搬走**
 */
internal data class TrashMoveResult(
    val recoverable: Int,
    val sourceCleanupFailed: Int,
    val rejected: Int = 0,
)

/** 还原的真实结果：UI 需要区分「副本已经没了」和「原位置写不进去」。 */
internal enum class TrashRestoreOutcome {
    RESTORED,
    /** 回收站里的副本已不存在（索引里的死条目）。 */
    PAYLOAD_MISSING,
    /** 原位置不可创建 / 不可写，或移动失败。 */
    TARGET_UNWRITABLE,
    /** 文件已还原，但索引写失败且已回滚。 */
    INDEX_FAILED,
}

internal fun finishCompletedTrashCopy(
    publishRecoverablePayload: () -> Boolean,
    deleteSource: () -> Boolean,
): TrashCopyFinish {
    if (!publishRecoverablePayload()) return TrashCopyFinish.NOT_PUBLISHED
    return if (deleteSource()) TrashCopyFinish.SOURCE_REMOVED else TrashCopyFinish.SOURCE_CLEANUP_FAILED
}

/**
 * 本地回收站：删除的本地文件/目录先进 `files/trash/`，可还原或彻底删除。
 * 索引是 `files/trash/index.json`（不依赖数据库，避免破坏性迁移）。
 */
class TrashService(
    private val appDirs: AppDirs,
    private val localVfs: LocalVfs,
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

    internal suspend fun moveToTrashDetailed(uris: List<VfsUri>): TrashMoveResult = withContext(Dispatchers.IO) {
        indexMutex.withLock {
            val entries = list().toMutableList()
            val pending = ArrayList<Entry>()
            val renamedPairs = ArrayList<Pair<File, File>>()
            val copiedEntries = ArrayList<Entry>()
            var cleanupFailed = 0
            var rejected = 0

            uris.forEach { uri ->
                if (uri.scheme != "local") return@forEach
                val originalPath = localVfs.absolutePath(uri)
                val src = File(originalPath)
                if (!src.exists() && !src.isSymlinkNoFollow()) return@forEach
                // 归属校验（审计 🔴1）：删回收站目录本身、它的祖先、或它内部的一项时不能搬。
                // 旧实现直接往下走：`renameTo` 把目录搬进自己的子树必然失败，于是退化成
                // copyTreeNoFollow（FileTrees 里**没有**包含性护栏，只有 copyThenDeleteNoFollow 有），
                // 逐层把副本拷进副本直到路径超长/分区写满；万一"成功"，
                // deleteTreeNoFollow(src) 又会把刚写出的 src/trash/<uuid> 一起删掉，
                // 索引里留下指向已不存在 payload 的条目。护栏放在这里，不动 vfs-api。
                if (isInTrashScope(src)) {
                    rejected++
                    Logx.w("TrashService", "refused to trash an entry that contains or is inside the trash directory")
                    return@forEach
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
                if (!saveMetadata(entry, pending = true)) return@forEach

                if (runCatching { src.renameTo(dest) }.getOrDefault(false)) {
                    // Source is already gone, so the pending marker itself is sufficient crash recovery.
                    saveMetadata(entry, pending = false)
                    pending += entry
                    renamedPairs += src to dest
                    return@forEach
                }

                val copied = runCatching { src.copyTreeNoFollow(dest, overwrite = false) }.getOrDefault(false)
                if (!copied) {
                    runCatching { dest.deleteTreeNoFollow() }
                    return@forEach
                }
                // Publish the complete copy before deleting any source child. If deletion is partial,
                // the intact payload remains visible and can be restored without overwriting the source.
                val finish = finishCompletedTrashCopy(
                    publishRecoverablePayload = { saveMetadata(entry, pending = false) },
                    deleteSource = { runCatching { src.deleteTreeNoFollow() }.getOrDefault(false) },
                )
                if (finish == TrashCopyFinish.NOT_PUBLISHED) {
                    runCatching { dest.deleteTreeNoFollow() }
                    return@forEach
                }
                pending += entry
                copiedEntries += entry
                if (finish == TrashCopyFinish.SOURCE_CLEANUP_FAILED) cleanupFailed++
            }
            if (pending.isEmpty()) return@withLock TrashMoveResult(0, cleanupFailed, rejected)

            if (save(entries + pending)) {
                TrashMoveResult(pending.size, cleanupFailed, rejected)
            } else {
                // Keep copied complete payloads: their completed sidecars make them recoverable even
                // when index.json cannot be written. Only roll back same-volume renames.
                var renameRollbackFailed = 0
                renamedPairs.asReversed().forEach { (src, dest) ->
                    val restored = runCatching { dest.renameTo(src) }.getOrDefault(false) || moveFile(dest, src)
                    if (!restored) renameRollbackFailed++
                }
                Logx.e("TrashService", "index save failed; retained ${copiedEntries.size} recoverable copied payload(s)")
                TrashMoveResult(copiedEntries.size + renameRollbackFailed, cleanupFailed, rejected)
            }
        }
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
     */
    private fun moveFile(from: File, to: File): Boolean =
        runCatching { from.renameTo(to) }.getOrDefault(false) ||
            runCatching {
                com.u707t.panelfm.core.vfs.copyThenDeleteNoFollow(from, to) ==
                    com.u707t.panelfm.core.vfs.CopyMoveResult.SOURCE_REMOVED
            }.getOrDefault(false)

    /** 兼容布尔接口：[restoreResult] 的 `RESTORED` 才是 true。 */
    suspend fun restore(entry: Entry): Boolean = restoreResult(entry) == TrashRestoreOutcome.RESTORED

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
            if (!moveFile(src, dest)) return@withLock TrashRestoreOutcome.TARGET_UNWRITABLE
            val remaining = list().filterNot { it.id == entry.id }
            if (save(remaining)) return@withLock TrashRestoreOutcome.RESTORED
            // 索引落盘失败：把已还原的文件放回回收站，避免出现「文件已离开但索引仍指向旧位置」。
            val rolledBack = moveFile(dest, src)
            if (!rolledBack) Logx.e("TrashService", "restore index failed and rollback failed: ${entry.name}")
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
