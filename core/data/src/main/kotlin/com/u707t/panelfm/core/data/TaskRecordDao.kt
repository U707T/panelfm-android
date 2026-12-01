package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.Cursor
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.vfs.VfsUri

/**
 * 一条已落盘的任务记录（v2.7.0「任务持久化 + 冷启动恢复」）。
 *
 * 只存**重建一次入队所必需**的字段，不存进度：进度属于「这一刻正在传什么」，
 * 进程被杀之后它已经没有意义；能续跑的只有 `.part` + [com.u707t.panelfm.core.transfer.ResumeStore]
 * 里的断点记录（两者互相独立，且断点按 source→dest 路径匹配）。
 *
 * [status] 取值见 [TaskRecordStatus]：
 *  - `RUNNING` / `QUEUED` / `PAUSED` / `WAITING`：进程被杀时还在跑 → 冷启动后提示「可继续」；
 *  - `DONE` / `FAILED` / `CANCELLED`：正常终态 → 只作为历史，不提示继续。
 */
data class TaskRecord(
    val id: Long,
    val taskId: String,
    val op: TransferOp,
    val title: String,
    val status: String,
    val bytes: Long,
    val fileCount: Int,
    val startedAt: Long,
    val endedAt: Long,
    val error: String?,
    val sources: List<VfsUri>,
    val destDir: VfsUri?,
    val verify: VerifyMode,
    val conflict: ConflictPolicy,
    val okCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
) {
    /** 进程被杀时仍在进行：冷启动应当提示「有未完成的任务」。 */
    val resumable: Boolean get() = status in TaskRecordStatus.UNFINISHED

    /** 列表一行：`复制 3 项 → /sdcard/Download`（拿不到目标时只写标题）。 */
    fun summary(): String = destDir?.let { "$title → ${it.displayPath}" } ?: title
}

object TaskRecordStatus {
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val PAUSED = "PAUSED"
    const val WAITING = "WAITING"
    const val DONE = "DONE"
    const val FAILED = "FAILED"
    const val CANCELLED = "CANCELLED"

    /** 非终态：进程被杀时还「在路上」的状态集合。 */
    val UNFINISHED = setOf(QUEUED, RUNNING, PAUSED, WAITING)

    /** 终态：不必提示继续，只在历史里留痕。 */
    val FINISHED = setOf(DONE, FAILED, CANCELLED)
}

/**
 * `task_record` 表的读写（v2.7.0）。
 *
 * 设计口径：
 *  - **一行 = 一次入队**，`task_id` 是引擎的 UUID，同一任务反复落盘用 UPDATE 而不是 INSERT
 *    （否则「暂停 / 恢复」十次就留十行）；
 *  - 落盘频率很低：入队 / 状态切换 / 终态各一次，**不跟进度**（进度每秒几十次，写库纯属浪费）；
 *  - 读侧一律容错：坏行 / 非法 URI 跳过而不是抛异常（与 [ResumeDao] 同口径）。
 */
class TaskRecordDao(private val db: PanelDb) {

    /** 入队时落一行（status = QUEUED）；已存在同 task_id 则覆盖。 */
    fun insert(record: TaskRecord) {
        val values = ContentValues().apply {
            put("task_id", record.taskId)
            put("op", record.op.name)
            put("title", record.title)
            put("status", record.status)
            put("bytes", record.bytes)
            put("file_count", record.fileCount)
            put("started_at", record.startedAt)
            put("ended_at", record.endedAt)
            if (record.error == null) putNull("error") else put("error", record.error)
            put("sources", encodeSources(record.sources))
            put("dest_dir", record.destDir?.toString() ?: "")
            put("verify", record.verify.name)
            put("conflict", record.conflict.name)
            put("ok_count", record.okCount)
            put("skipped_count", record.skippedCount)
            put("failed_count", record.failedCount)
        }
        val existing = idOf(record.taskId)
        if (existing == null) {
            db.writableDatabase.insert("task_record", null, values)
        } else {
            db.writableDatabase.update("task_record", values, "id = ?", arrayOf(existing.toString()))
        }
    }

    /** 状态推进（不改其它列）。找不到 task_id 时静默忽略 —— 记录被清理过不算错误。 */
    fun updateStatus(taskId: String, status: String, error: String? = null, endedAt: Long = 0L) {
        val values = ContentValues().apply {
            put("status", status)
            if (error == null) putNull("error") else put("error", error)
            if (endedAt > 0L) put("ended_at", endedAt)
        }
        runCatching {
            db.writableDatabase.update("task_record", values, "task_id = ?", arrayOf(taskId))
        }
    }

    /** 终态摘要（成功 / 跳过 / 失败 / 字节）。 */
    fun updateOutcome(taskId: String, ok: Int, skipped: Int, failed: Int, bytes: Long) {
        val values = ContentValues().apply {
            put("ok_count", ok)
            put("skipped_count", skipped)
            put("failed_count", failed)
            put("bytes", bytes)
        }
        runCatching {
            db.writableDatabase.update("task_record", values, "task_id = ?", arrayOf(taskId))
        }
    }

    fun delete(taskId: String) {
        runCatching { db.writableDatabase.delete("task_record", "task_id = ?", arrayOf(taskId)) }
    }

    /** 全部记录，最近在前；跳过 `task_id` 为空的老行（v4 之前的表结构留下的）。 */
    fun all(limit: Int = 100): List<TaskRecord> {
        val out = ArrayList<TaskRecord>()
        db.readableDatabase.query(
            "task_record", null, "task_id != ''", null, null, null, "started_at DESC", limit.toString(),
        ).use { c ->
            while (c.moveToNext()) c.toRecord()?.let { out.add(it) }
        }
        return out
    }

    /** 冷启动提示用：进程被杀时还没跑完的任务。 */
    fun unfinished(): List<TaskRecord> = all().filter { it.resumable }

    /** 清理早于 [before] 的终态记录（非终态一律保留，它们是「可继续」的依据）。 */
    fun purgeFinishedBefore(before: Long) {
        runCatching {
            db.writableDatabase.delete(
                "task_record",
                "started_at < ? AND status IN (?, ?, ?)",
                arrayOf(before.toString(), TaskRecordStatus.DONE, TaskRecordStatus.FAILED, TaskRecordStatus.CANCELLED),
            )
        }
    }

    private fun idOf(taskId: String): Long? = db.readableDatabase.query(
        "task_record", arrayOf("id"), "task_id = ?", arrayOf(taskId), null, null, null, "1",
    ).use { c -> if (c.moveToFirst()) c.getLong(0) else null }

    private fun Cursor.toRecord(): TaskRecord? {
        val taskId = getStringOrNull("task_id") ?: return null
        if (taskId.isEmpty()) return null
        val op = runCatching {
            TransferOp.valueOf(getStringOrNull("op") ?: return null)
        }.getOrNull() ?: return null
        val dest = getStringOrNull("dest_dir")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { VfsUri.parse(it) }.getOrNull() }
        return TaskRecord(
            id = getLong(getColumnIndexOrThrow("id")),
            taskId = taskId,
            op = op,
            title = getStringOrNull("title") ?: op.name,
            status = getStringOrNull("status") ?: TaskRecordStatus.QUEUED,
            bytes = getLong(getColumnIndexOrThrow("bytes")),
            fileCount = getInt(getColumnIndexOrThrow("file_count")),
            startedAt = getLong(getColumnIndexOrThrow("started_at")),
            endedAt = getLong(getColumnIndexOrThrow("ended_at")),
            error = getStringOrNull("error"),
            sources = decodeSources(getStringOrNull("sources")),
            destDir = dest,
            verify = runCatching { VerifyMode.valueOf(getStringOrNull("verify") ?: "NONE") }
                .getOrDefault(VerifyMode.NONE),
            conflict = runCatching { ConflictPolicy.valueOf(getStringOrNull("conflict") ?: "ASK") }
                .getOrDefault(ConflictPolicy.ASK),
            okCount = getIntOrZero("ok_count"),
            skippedCount = getIntOrZero("skipped_count"),
            failedCount = getIntOrZero("failed_count"),
        )
    }

    private fun Cursor.getStringOrNull(name: String): String? {
        val i = getColumnIndex(name)
        return if (i < 0 || isNull(i)) null else getString(i)
    }

    private fun Cursor.getIntOrZero(name: String): Int {
        val i = getColumnIndex(name)
        return if (i < 0) 0 else getInt(i)
    }

    internal companion object {
        /**
         * 源列表编码：一行一个 URI，`\n` 分隔。
         *
         * 不用 JSON：URI 里可能带 `|`（历史遗留写法用过 `|` 分隔），但换行是
         * `VfsUri.toString()` 里被百分号转义过的字符，不会被路径内容污染。
         */
        fun encodeSources(sources: List<VfsUri>): String = sources.joinToString("\n") { it.toString() }

        fun decodeSources(raw: String?): List<VfsUri> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split('\n')
                .filter { it.isNotBlank() }
                .mapNotNull { runCatching { VfsUri.parse(it) }.getOrNull() }
        }
    }
}
