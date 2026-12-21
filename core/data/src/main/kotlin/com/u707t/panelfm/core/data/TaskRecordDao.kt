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
 *  - `INTERRUPTED`：上次进程被杀后由冷启动收敛出来的终态（2026-12-22 审计 audit-transfer#1）→
 *    只作为历史，不重复提示；是否还能接着传与这里无关（见 [TaskRecordStatus.INTERRUPTED] 的说明）。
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

    /**
     * 冷启动收敛出来的「上次没跑完」终态（2026-12-22 审计 audit-transfer#1 / audit-editor-data#2）。
     *
     * ## 为什么必须有一个单独的终态
     *
     * 进程被杀（被系统回收 / 崩溃 / 用户强停）后，行会永远停在 RUNNING / QUEUED / PAUSED / WAITING：
     *  - 「上次有 N 个任务没有跑完」横幅**每次冷启动都复现**，用户点掉也没用；
     *  - 历史区**永久多一条**（30 天清理只清终态，非终态永远清不到）。
     *
     * 复用 `CANCELLED` 不行：它的 UI 文案是「已取消」（用户主动取消），而这些行是进程被杀留下的，
     * 写「已取消」是假账，用户会以为有人点过取消。继续留在 `UNFINISHED` 更不行 —— 那正是上面两个症状。
     *
     * ## 归入 [FINISHED] 意味着什么（以及不意味着什么）
     *
     * 只影响两件事：`unfinished()` 不再选中它（横幅只提示一次）、`purgeFinishedBefore` 按保留期清它。
     * **不影响续传**：可续传靠目标目录里的 `.part` 与 [com.u707t.panelfm.core.transfer.ResumeStore]
     * 的断点记录（按 source→dest 匹配），与任务记录的状态完全无关；所以把它降级成终态之后，
     * 用户重新发起同一个复制 / 移动仍然会从断点接着传。
     */
    const val INTERRUPTED = "INTERRUPTED"

    /** 非终态：进程被杀时还「在路上」的状态集合。 */
    val UNFINISHED = setOf(QUEUED, RUNNING, PAUSED, WAITING)

    /** 终态：不必提示继续，只在历史里留痕（并参与保留期清理）。 */
    val FINISHED = setOf(DONE, FAILED, CANCELLED, INTERRUPTED)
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
     * 进程被杀时还没跑完的任务（非终态行）。
     *
     * 现在的唯一调用方是 [demoteUnfinishedAtStartup]：冷启动先读它、再把这些行降级成
     * [TaskRecordStatus.INTERRUPTED]（2026-12-22 审计）。想「提示上次没跑完」请用收敛的返回值，
     * 不要另起一条读路径 —— 那会让「横幅每次冷启动复现」的问题再回来。
     *
     * ⚠️ 用 SQL 直查 `status IN (...)`，**不能** `all(limit).filter{...}`：
     * `LIMIT` 作用在排序之后，任务历史超过 limit 条时，真正未完成的那条可能被截掉 ——
     * 「冷启动提示」正好在这种长期使用的场景里失效。
     */
    fun unfinished(): List<TaskRecord> {
        val statuses = TaskRecordStatus.UNFINISHED.toList()
        val placeholders = placeholders(statuses)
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
     * 清理早于 [before] 的记录（保留期外的历史）。
     *
     * ⚠️ 按 `ended_at` 而不是 `started_at`：一个跑了很久的任务刚完成时，
     * `started_at` 可能已经超过保留期，按它清理会**立刻删掉刚结束的记录**。
     * `ended_at` 为 0（老数据 / 异常终止）时回退看 `started_at`。
     *
     * 2026-12-22 审计 audit-transfer#1：再加一条「**非终态但早已超期**」的清理。
     * 这一支只看 `started_at`：非终态没有可信的结束时间，等它自然过期没有意义。
     * 不能因为「非终态」就永久留着 —— 那是「历史永久多一条」的另一半根因。
     *
     * 和 [demoteUnfinishedAtStartup] 的**执行顺序**（AppContainer 里清理在前、收敛在后）决定了两种分工：
     *  - 超期（> 保留期）的遗留非终态行：由这一支**直接删掉**，不会进冷启动横幅（太旧，断点记录也早在
     *    7 天前就被 [ResumeDao] 清掉了，提示「断点已保留」反而是假话）；
     *  - 保留期内的遗留行：留给收敛步骤降级成 [TaskRecordStatus.INTERRUPTED]，并在横幅里提示一次。
     * 这一支同时是「收敛写库失败」的兜底（否则那类行会永远留着）。
     * （续传不靠这些行，所以清掉它们不会让任何断点失效；见 [TaskRecordStatus.INTERRUPTED]。）
     */
    fun purgeFinishedBefore(before: Long) {
        val (where, args) = purgeWhereFinished(before)
        runCatching {
            db.writableDatabase.delete("task_record", where, args)
        }
    }

    /**
     * 冷启动收敛（2026-12-22 审计 audit-transfer#1 与 audit-editor-data#2 同根因）。
     *
     * ## 做什么
     *
     * 把**早于本次进程启动**的非终态行降级成终态 [TaskRecordStatus.INTERRUPTED]，返回值就是
     * 被降级的这些行（调用方在内存里渲染「本次启动」的一次性横幅）。落库之后：
     *  - 下一次冷启动 `unfinished()` 读不到它们 → 横幅不再复现（只提示一次）；
     *  - 它们进了 [TaskRecordStatus.FINISHED]，30 天后由 [purgeFinishedBefore] 按保留期清掉，
     *    历史不会再因为「每次被杀都多一条」而无限增长。
     *
     * ## 边界（三条都必须守住）
     *
     * 1. `started_at < [processStartedAt]`：本次进程刚入队的任务一律不动 —— 降级一个正在跑的任务
     *    等于把它的现场状态写坏，而且它随后的状态推进会把这个假终态又覆盖回去，白折腾。
     * 2. **不删行**：用户可见的历史必须留着（「上次跑到哪、为什么中断」是排障线索），这里只换状态。
     *    真正的删除只发生在保留期清理与用户「清空任务列表」。
     * 3. **不碰续传语义**：可续传靠 `.part` + ResumeStore 的断点记录，与记录状态无关
     *    （见 [TaskRecordStatus.INTERRUPTED] 的说明）。所以这里降级是安全的，
     *    绝不要为了「收敛」去删 `.part` 或断点记录。
     */
    fun demoteUnfinishedAtStartup(processStartedAt: Long): List<TaskRecord> {
        // 读侧复用 unfinished()（同样是 SQL 直查、不受 LIMIT 影响），再按本次进程启动时刻过滤。
        val stale = runCatching { unfinished() }.getOrDefault(emptyList())
            .filter { TaskRecordDao.convergenceStatusOf(it.status, it.startedAt, processStartedAt) != null }
        if (stale.isEmpty()) return emptyList()
        stale.forEach { row -> runCatching { updateStatus(row.taskId, TaskRecordStatus.INTERRUPTED) } }
        // 返回值带上**收敛后**的状态：调用方不应该再把这些行当成「进行中」。
        // ended_at 刻意保持 0：我们并不知道它到底什么时候死的，写一个假的结束时间会让历史撒谎；
        // 保留期清理对 ended_at=0 的行回退看 started_at，所以不会被永久留存。
        return stale.map { it.copy(status = TaskRecordStatus.INTERRUPTED) }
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

        /**
         * 冷启动收敛判据（纯函数，单测 `TaskRecordConvergenceTest` 钉住）。
         *
         * 只有「**非终态** 且 **开始于本次进程启动之前**」的行才降级：前者说明它属于上一次进程，
         * 后者把本次进程刚入队的任务排除在外（见 [demoteUnfinishedAtStartup] 的边界 1）。
         */
        internal fun convergenceStatusOf(status: String, startedAt: Long, processStartedAt: Long): String? =
            if (status in TaskRecordStatus.UNFINISHED && startedAt < processStartedAt) {
                TaskRecordStatus.INTERRUPTED
            } else {
                null
            }

        /**
         * [purgeFinishedBefore] 的 WHERE 子句（纯函数，单测钉住「状态集合全覆盖」）。
         *
         * ⚠️ 占位符一律从 [TaskRecordStatus.FINISHED] / [TaskRecordStatus.UNFINISHED] **推导**，
         * 不手写状态常量：以后新增状态时忘了改这里，那类行要么永远清不掉，要么被误删 ——
         * 两种都不会报错，只会在用久了以后慢慢显形。
         *
         * ⚠️⚠️ 时间参数**必须**显式 `CAST(? AS INTEGER)`（2026-12-22 复核：真机级缺陷）。
         * `SQLiteDatabase.delete(table, where, whereArgs)` 的 whereArgs 是 `Array<String>`，
         * Android 把每个参数都按 **TEXT** 绑定；而 `CASE ... END` 这类**表达式没有亲和性**，
         * SQLite 就按存储类比较 —— `INTEGER < TEXT` 恒为真（整数总是排在文本之前），
         * 于是「按结束时间过期」退化成「所有终态行无条件删除」：刚 DONE 的任务、上次启动刚收敛的
         * INTERRUPTED 全被清掉，历史直接空。
         * 普通列（`started_at`）有 INTEGER 亲和性、能自己把 `'500'` 转成整数，所以只有 CASE 那一支坏，
         * 但两支都显式 CAST 才是同口径、不依赖列亲和性（见 `.panelfm-tools/runs/fix-data-2/check_purge_sql.py`
         * 的真实 SQLite 验证：去掉 CAST 就会多删 new-done / new-cancelled / new-interrupted）。
         */
        internal fun purgeWhereFinished(before: Long): Pair<String, Array<String>> {
            val terminal = TaskRecordStatus.FINISHED.toList()
            val unfinished = TaskRecordStatus.UNFINISHED.toList()
            val cutoff = before.toString()
            val where = "((status IN (${placeholders(terminal)}) " +
                // 终态按结束时间过期；ended_at=0（老行 / 冷启动收敛出来的行）回退看 started_at。
                "AND CAST(CASE WHEN ended_at > 0 THEN ended_at ELSE started_at END AS INTEGER) < CAST(? AS INTEGER)) " +
                // 兜底：非终态只看 started_at（它们没有可信的结束时间）。
                "OR (status IN (${placeholders(unfinished)}) AND CAST(started_at AS INTEGER) < CAST(? AS INTEGER)))"
            val args = (terminal + cutoff + unfinished + cutoff).toTypedArray()
            return where to args
        }

        private fun placeholders(statuses: List<String>): String = statuses.joinToString(",") { "?" }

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
