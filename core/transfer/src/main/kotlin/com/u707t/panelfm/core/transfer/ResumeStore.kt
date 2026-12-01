package com.u707t.panelfm.core.transfer

import com.u707t.panelfm.core.vfs.VfsUri

/** 断点续传状态（持久化实现在 :core:data）。 */
data class ResumeEntry(
    val taskId: String,
    val itemIndex: Int,
    val source: VfsUri,
    val dest: VfsUri,
    val tempUri: VfsUri?,
    val offset: Long,
    val total: Long,
    /** 源文件修改时间（秒级字符串）——用于校验「断点属于同一个源文件」，源被替换时不误续 */
    val validator: String?,
    val updatedAt: Long,
)

/**
 * 断点续传状态存储。
 *
 * 关键语义（修复「取消后再传不会从断点继续」）：
 *  - 按 **(source, dest) 路径** 查找，而不是按任务 id —— 任务每次入队都是新的 UUID，
 *    按任务 id 查找会让续传永远命中不了（旧实现的隐蔽 bug）。
 *  - 取消任务时**不清空**记录（本地 / SFTP / SMB 目标会保留 `.part` 供下次续传）；
 *    单文件完成后用 [clearFor] 清理；过期记录由 [purgeStale] 定期清理。
 */
interface ResumeStore {
    suspend fun save(entry: ResumeEntry)

    /** 查找与 (source → dest) 匹配的最近一条断点记录 */
    suspend fun findFor(source: VfsUri, dest: VfsUri): ResumeEntry?

    /** 单文件完成后清理对应断点记录 */
    suspend fun clearFor(source: VfsUri, dest: VfsUri)

    /** 清理早于 [before] 的过期记录（防止取消/失败留下的记录无限累积） */
    suspend fun purgeStale(before: Long)

    /**
     * 列出全部断点记录，最近更新的在前（v2.7.0「断点续传可见化」）。
     *
     * 为什么必须给用户看得见：`.part` 与断点记录都是「取消 / 失败 / 进程被杀」留下的，
     * 过去它们只存在于数据库里 —— 用户既不知道有半截文件占着空间，也没有任何入口清掉，
     * 只能等 7 天的 `purgeStale` 自动过期。默认实现返回空表，便于测试桩只实现必需的方法。
     */
    suspend fun list(): List<ResumeEntry> = emptyList()

    /** 删除一条断点记录（用户在「断点续传」页手动清理）。 */
    suspend fun clear(entry: ResumeEntry) = clearFor(entry.source, entry.dest)
}

class InMemoryResumeStore : ResumeStore {
    private val map = mutableMapOf<String, ResumeEntry>()

    private fun key(entry: ResumeEntry) = "${entry.source}→${entry.dest}"

    override suspend fun save(entry: ResumeEntry) {
        map[key(entry)] = entry
    }

    override suspend fun findFor(source: VfsUri, dest: VfsUri): ResumeEntry? =
        map.values.filter { it.source == source && it.dest == dest }.maxByOrNull { it.updatedAt }

    override suspend fun clearFor(source: VfsUri, dest: VfsUri) {
        map.values.removeAll { it.source == source && it.dest == dest }
    }

    override suspend fun purgeStale(before: Long) {
        map.values.removeAll { it.updatedAt < before }
    }

    override suspend fun list(): List<ResumeEntry> = map.values.sortedByDescending { it.updatedAt }

    override suspend fun clear(entry: ResumeEntry) = clearFor(entry.source, entry.dest)
}
