package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.Cursor
import com.u707t.panelfm.core.common.Logx
import com.u707t.panelfm.core.transfer.ResumeEntry
import com.u707t.panelfm.core.transfer.ResumeStore
import com.u707t.panelfm.core.vfs.VfsUri

/**
 * 断点续传状态持久化：进程被杀也能继续（按 source→dest 路径续传，见 [ResumeStore] 注释）。
 *
 * @param partCleaner 记录被**显式删除 / 过期清理**时，尽力清掉目标目录里的 `.part`
 *   半截文件（v2.7.6，审计 🟡4）。由 app 层注入（要用 VFS 定位到目标所在会话），
 *   core:data 不直接依赖协议实现。清理失败只记日志，记录本身仍会删除。
 *   注意：单文件成功后的 [clearFor] **不调用**它 —— 那时 `.part` 已被 commit 消费。
 */
class ResumeDao(
    private val db: PanelDb,
    private val partCleaner: suspend (ResumeEntry) -> Unit = {},
) : ResumeStore {

    override suspend fun save(entry: ResumeEntry) {
        val values = ContentValues().apply {
            put("task_id", entry.taskId)
            put("item_index", entry.itemIndex)
            put("source", entry.source.toString())
            put("dest", entry.dest.toString())
            put("temp_uri", entry.tempUri?.toString())
            put("offset_done", entry.offset)
            put("total_size", entry.total)
            put("validator", entry.validator)
            put("updated_at", entry.updatedAt)
        }
        db.writableDatabase.insertWithOnConflict("resume_entry", null, values, 5 /* CONFLICT_REPLACE */)
    }

    override suspend fun findFor(source: VfsUri, dest: VfsUri): ResumeEntry? {
        db.readableDatabase.query(
            "resume_entry", null, "source = ? AND dest = ?",
            arrayOf(source.toString(), dest.toString()), null, null, "updated_at DESC", "1",
        ).use { c ->
            if (!c.moveToFirst()) return null
            return c.toEntry()
        }
    }
    override suspend fun clearFor(source: VfsUri, dest: VfsUri) {
        db.writableDatabase.delete(
            "resume_entry", "source = ? AND dest = ?",
            arrayOf(source.toString(), dest.toString()),
        )
    }

    override suspend fun purgeStale(before: Long) {
        // 先尽力清掉过期记录对应的 .part 再删行（v2.7.6，审计 🟡4）：
        // 只删记录会让半截文件变成无主残片，默认「不显示隐藏文件」下用户根本看不见。
        staleEntries(before).forEach { entry -> cleanupPart(entry) }
        db.writableDatabase.delete("resume_entry", "updated_at < ?", arrayOf(before.toString()))
    }

    /** 过期记录（不按 source→dest 去重：同 pair 的旧行也要清掉各自可能留下的残片）。 */
    private fun staleEntries(before: Long): List<ResumeEntry> =
        db.readableDatabase.query(
            "resume_entry", null, "updated_at < ?", arrayOf(before.toString()), null, null, null,
        ).use { c ->
            buildList { while (c.moveToNext()) c.toEntry()?.let { add(it) } }
        }

    /**
     * 全部断点记录（v2.7.0「断点续传可见化」）：最近更新的在前。
     *
     * 坏行（URI 解析失败 / 半截记录）直接跳过 —— 与 [findFor] 同口径，
     * 一条坏记录不能让整个「断点」页面打不开。
     *
     * ## 必须按 (source, dest) 去重
     *
     * 表主键是 `PRIMARY KEY(task_id, item_index)`，同一对 (source, dest) **可以有多行**：
     * 重试失败项会产生新 task_id，同一个文件往同一目录复制两次也是。
     * 而接口契约（[ResumeStore.list] 的 KDoc）与 `InMemoryResumeStore` 都是「一对只返回一条」。
     *
     * 不去重有两个后果，都会炸在 UI 上：
     *  - `ResumeScreen` 用 `"$source→$dest"` 当 LazyColumn 的 key，重复直接抛
     *    `IllegalArgumentException: Key ... was already used`，整个页面崩溃；
     *  - 用户点「删除记录」时 [clear] 会删掉该 pair 的所有行，删一条等于删两条。
     *
     * 保留 `updatedAt` 最大的那条（与 [InMemoryResumeStore] 口径一致）。
     */
    override suspend fun list(): List<ResumeEntry> {
        val best = LinkedHashMap<String, ResumeEntry>()
        db.readableDatabase.query(
            "resume_entry", null, null, null, null, null, "updated_at DESC",
        ).use { c ->
            while (c.moveToNext()) {
                val entry = c.toEntry() ?: continue
                val key = "${entry.source}\u0000${entry.dest}"
                // 查询已按 updated_at DESC，先到的那条就是最新的
                best.putIfAbsent(key, entry)
            }
        }
        return best.values.toList()
    }

    override suspend fun clear(entry: ResumeEntry) {
        // 用户主动删记录：半截文件也一起清（尽力而为），否则它会变成隐藏残片白占空间
        cleanupPart(entry)
        db.writableDatabase.delete(
            "resume_entry", "task_id = ? AND item_index = ? AND updated_at = ?",
            arrayOf(entry.taskId, entry.itemIndex.toString(), entry.updatedAt.toString()),
        )
    }

    /** 调用注入的清理器；失败只记日志，绝不让「清残片」阻碍「删记录」。 */
    private suspend fun cleanupPart(entry: ResumeEntry) {
        runCatching { partCleaner(entry) }
            .onFailure { Logx.w("ResumeDao", "part cleanup failed for ${entry.dest.path}: ${it.message}") }
    }

    /**
     * 行 → [ResumeEntry]。
     *
     * 注意：本方法必须在**非法行**上返回 null 而不是抛异常 —— 断点表由进程被杀 / 断电
     * 等场景写入，出现半截记录并不罕见；一条坏记录不能把整个续传链路打崩（旧实现直接
     * `VfsUri.parse`，异常会冒到传输任务的 catch-all，表现为「续传永远失败」）。
     */
    private fun Cursor.toEntry(): ResumeEntry? {
        val source = runCatching { VfsUri.parse(getString(getColumnIndexOrThrow("source"))) }.getOrNull()
            ?: return null
        val dest = runCatching { VfsUri.parse(getString(getColumnIndexOrThrow("dest"))) }.getOrNull()
            ?: return null
        return ResumeEntry(
            taskId = getString(getColumnIndexOrThrow("task_id")) ?: return null,
            itemIndex = getInt(getColumnIndexOrThrow("item_index")),
            source = source,
            dest = dest,
            tempUri = getString(getColumnIndexOrThrow("temp_uri"))?.let { runCatching { VfsUri.parse(it) }.getOrNull() },
            offset = getLong(getColumnIndexOrThrow("offset_done")),
            total = getLong(getColumnIndexOrThrow("total_size")),
            validator = getString(getColumnIndexOrThrow("validator")),
            updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
        )
    }
}
