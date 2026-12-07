package com.u707t.panelfm.core.data

import android.content.ContentValues
import android.database.Cursor
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.vfs.VfsUri
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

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
    /**
     * 本次任务**实际通过校验**的文件数与**最终仍未通过**的校验数（Wave B · A1，v2.8.0）。
     *
     * 只存配置（[verify]）不能证明校验执行过：服务端快路径 / `VerifyMode.NONE` 时
     * 一个文件都没校验，历史里却和「校验通过」长得一样。老行默认 0 = 未记录。
     */
    val verifiedCount: Int = 0,
    val failedVerify: Int = 0,
    /** 失败项重试时的实际目标，包含子目录和「保留两者」产生的新名称。 */
    val destinations: Map<VfsUri, VfsUri> = emptyMap(),
) {
    /** 进程被杀时仍在进行：冷启动应当提示「有未完成的任务」。 */
    val resumable: Boolean get() = status in TaskRecordStatus.UNFINISHED

    /** 列表一行：`复制 3 项 → /sdcard/Download`（拿不到目标时只写标题）。 */
    fun summary(): String = destDir?.let { "$title → ${it.displayPath}" } ?: title

    /** 本次任务「校验结果」一行（Wave B · A1）：历史与任务详情共用同一口径。 */
    fun verifyResultText(): String = verifyResultText(verify, verifiedCount, failedVerify)
}

/**
 * 把「校验配置 + 实际执行结果」渲染成人话（Wave B · A1）。
 *
 * 关键约束：**没有校验过的文件不能显示成 0 失败**。开了 HASH 但走服务端快路径、
 * 或设置里根本没开校验时，返回明确的「未校验」而不是「失败 0 个」。
 */
fun verifyResultText(mode: VerifyMode, verifiedCount: Int, failedVerify: Int): String = when {
    mode == VerifyMode.NONE -> "未校验（未开启校验）"
    failedVerify > 0 && verifiedCount > 0 -> "已校验 $verifiedCount 个，失败 $failedVerify 个"
    failedVerify > 0 -> "校验失败 $failedVerify 个"
    verifiedCount > 0 -> "已校验 $verifiedCount 个，全部通过"
    else -> "未校验（本次没有经过校验的文件）"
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

    /**
     * 入队时落一行（status = QUEUED）。
     *
     * 用 `insertWithOnConflict(CONFLICT_REPLACE)` 而不是「先查 id 再 insert/update」：
     * 后者是两步非原子操作（中间可能被并发的状态更新插入），且每次要扫两遍表。
     * `task_id` 上有 UNIQUE 索引（PanelDb 的 v5 迁移建立），冲突时整行替换即为幂等 upsert。
     */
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
            put("verified_count", record.verifiedCount)
            put("failed_verify", record.failedVerify)
            put("destinations", encodeDestinations(record.destinations))
        }
        runCatching {
            db.writableDatabase.insertWithOnConflict(
                "task_record", null, values, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    /**
     * 状态推进（不改其它列）。
     *
     * ⚠️ [error] 是三态：`null` = **不改动** error 列（只推进 status），
     * 非 null = 写入该错误文案。旧实现无条件 `putNull("error")`，
     * 于是「非终态任务被移除 → 写 CANCELLED」会把已有的终态错误信息清掉。
     */
    fun updateStatus(taskId: String, status: String, error: String? = null, endedAt: Long = 0L) {
        val values = ContentValues().apply {
            put("status", status)
            if (error != null) put("error", error)
            if (endedAt > 0L) put("ended_at", endedAt)
        }
        runCatching {
            db.writableDatabase.update("task_record", values, "task_id = ?", arrayOf(taskId))
        }
    }

    /** 显式清空 error（需要「把错误抹掉」的调用方用它，而不是靠 updateStatus 的默认参数）。 */
    fun clearError(taskId: String) {
        runCatching {
            db.writableDatabase.update(
                "task_record",
                ContentValues().apply { putNull("error") },
                "task_id = ?",
                arrayOf(taskId),
            )
        }
    }

    /** 终态摘要（成功 / 跳过 / 失败 / 字节 / 校验结果）。 */
    fun updateOutcome(
        taskId: String,
        ok: Int,
        skipped: Int,
        failed: Int,
        bytes: Long,
        verifiedCount: Int = 0,
        failedVerify: Int = 0,
    ) {
        val values = ContentValues().apply {
            put("ok_count", ok)
            put("skipped_count", skipped)
            put("failed_count", failed)
            put("bytes", bytes)
            put("verified_count", verifiedCount)
            put("failed_verify", failedVerify)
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

    /**
     * 冷启动提示用：进程被杀时还没跑完的任务。
     *
     * ⚠️ 用 SQL 直查 `status IN (...)`，**不能** `all(limit).filter{...}`：
     * `LIMIT` 作用在排序之后，任务历史超过 limit 条时，真正未完成的那条可能被截掉 ——
     * 「冷启动提示」正好在这种长期使用的场景里失效。
     */
    fun unfinished(): List<TaskRecord> {
        val statuses = TaskRecordStatus.UNFINISHED.toList()
        val placeholders = statuses.joinToString(",") { "?" }
        val out = ArrayList<TaskRecord>()
        db.readableDatabase.query(
            "task_record", null,
            "task_id != '' AND status IN ($placeholders)",
            statuses.toTypedArray(), null, null, "started_at DESC",
        ).use { c ->
            while (c.moveToNext()) c.toRecord()?.let { out.add(it) }
        }
        return out
    }

    /**
     * 清理早于 [before] 的终态记录（非终态一律保留，它们是「可继续」的依据）。
     *
     * ⚠️ 按 `ended_at` 而不是 `started_at`：一个跑了很久的任务刚完成时，
     * `started_at` 可能已经超过保留期，按它清理会**立刻删掉刚结束的记录**。
     * `ended_at` 为 0（老数据 / 异常终止）时回退看 `started_at`。
     */
    fun purgeFinishedBefore(before: Long) {
        runCatching {
            db.writableDatabase.delete(
                "task_record",
                "status IN (?, ?, ?) AND (CASE WHEN ended_at > 0 THEN ended_at ELSE started_at END) < ?",
                arrayOf(
                    TaskRecordStatus.DONE, TaskRecordStatus.FAILED, TaskRecordStatus.CANCELLED,
                    before.toString(),
                ),
            )
        }
    }

    private fun Cursor.toRecord(): TaskRecord? {
        val taskId = getStringOrNull("task_id") ?: return null
        if (taskId.isEmpty()) return null
        val op = runCatching {
            TransferOp.valueOf(getStringOrNull("op") ?: return null)
        }.getOrNull() ?: return null
        val dest = getStringOrNull("dest_dir")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { VfsUri.parseStored(it) }.getOrNull() }
        // 映射损坏时不能回退到 destDir/文件名，否则重跑可能覆盖错误位置的文件。
        val destinations = decodeDestinations(getStringOrNull("destinations")) ?: return null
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
            verifiedCount = getIntOrZero("verified_count"),
            failedVerify = getIntOrZero("failed_verify"),
            destinations = destinations,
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
        private val sourceSerializer = ListSerializer(String.serializer())
        private val destinationSerializer = MapSerializer(String.serializer(), String.serializer())

        fun encodeDestinations(destinations: Map<VfsUri, VfsUri>): String =
            Json.encodeToString(destinationSerializer, destinations.entries.associate { it.key.toString() to it.value.toString() })

        /** 缺列的旧记录没有映射；坏数据返回 null，由读侧跳过整条记录。 */
        fun decodeDestinations(raw: String?): Map<VfsUri, VfsUri>? = runCatching {
            Json.decodeFromString(destinationSerializer, raw ?: "{}").entries.associate {
                VfsUri.parseStored(it.key) to VfsUri.parseStored(it.value)
            }
        }.getOrNull()

        /**
         * 新记录使用 JSON 数组，文件名里的换行不会变成多个源；读取仍兼容旧版逐行 URI。
         */
        fun encodeSources(sources: List<VfsUri>): String =
            Json.encodeToString(sourceSerializer, sources.map { it.toString() })

        fun decodeSources(raw: String?): List<VfsUri> {
            if (raw.isNullOrBlank()) return emptyList()
            val values = if (raw.trimStart().startsWith("[")) {
                runCatching { Json.decodeFromString(sourceSerializer, raw) }.getOrElse { return emptyList() }
            } else raw.split('\n')
            return values
                .filter { it.isNotBlank() }
                .mapNotNull { runCatching { VfsUri.parseStored(it) }.getOrNull() }
        }
    }
}
