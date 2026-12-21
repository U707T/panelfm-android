package com.u707t.panelfm.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 冷启动任务记录收敛（2026-12-22 审计 audit-transfer#1 / audit-editor-data#2）。
 *
 * 本机没有 Android SDK，`SQLiteDatabase` 不能真跑；这里钉住的是两件**纯逻辑**：
 *  - 哪些行该被降级成 [TaskRecordStatus.INTERRUPTED]（[TaskRecordStatus] 集合语义）；
 *  - 保留期清理的 WHERE 子句**覆盖**全部状态（少写一个状态 = 那类行永远清不掉，且不报错）。
 */
class TaskRecordConvergenceTest {

    private val processStart = 1_000_000L

    @Test
    fun `早于本次启动的非终态行被降级为 INTERRUPTED`() {
        TaskRecordStatus.UNFINISHED.forEach { status ->
            assertEquals(
                "$status 属于上次进程的遗留行，必须收敛成终态",
                TaskRecordStatus.INTERRUPTED,
                TaskRecordDao.convergenceStatusOf(status, processStart - 1, processStart),
            )
        }
    }

    @Test
    fun `本次进程刚入队的行绝不被降级`() {
        TaskRecordStatus.UNFINISHED.forEach { status ->
            assertNull(
                "$status 是本次进程的行（started_at 等于/晚于进程启动），降级会写坏现场",
                TaskRecordDao.convergenceStatusOf(status, processStart, processStart),
            )
            assertNull(
                TaskRecordDao.convergenceStatusOf(status, processStart + 1, processStart),
            )
        }
    }

    @Test
    fun `终态行不会被重复降级`() {
        TaskRecordStatus.FINISHED.forEach { status ->
            assertNull(
                "$status 已经是终态（含 INTERRUPTED 自身），再降级会把历史改写",
                TaskRecordDao.convergenceStatusOf(status, processStart - 1, processStart),
            )
        }
    }

    @Test
    fun `INTERRUPTED 是终态且不再可续，但与已取消区分开`() {
        assertTrue(TaskRecordStatus.INTERRUPTED in TaskRecordStatus.FINISHED)
        assertFalse(TaskRecordStatus.INTERRUPTED in TaskRecordStatus.UNFINISHED)
        // 只有「非终态」才可续（resumable 只是提示口径；真正的续传靠 .part + 断点记录）
        assertFalse(sampleRecord(TaskRecordStatus.INTERRUPTED).resumable)
        assertTrue(sampleRecord(TaskRecordStatus.RUNNING).resumable)
        // 文案必须与「已取消」不同：进程被杀 ≠ 用户主动取消
        assertTrue(TaskRecordStatus.INTERRUPTED != TaskRecordStatus.CANCELLED)
    }

    @Test
    fun `清理子句覆盖全部终态状态`() {
        val (where, args) = TaskRecordDao.purgeWhereFinished(500L)
        // 占位符数量必须等于参数数量，否则 SQLite 直接报错（「WHERE 里少一个 ?」很容易漏）
        assertEquals("占位符与参数数量要一致", where.count { it == '?' }, args.size)
        val terminal = TaskRecordStatus.FINISHED.toList()
        // 终态一支：每个终态都要在子句里（用 ? 拼的，所以只校验参数里包含了全部状态值）
        terminal.forEach { status ->
            assertTrue("$status 必须在清理参数里", status in args)
        }
        TaskRecordStatus.UNFINISHED.forEach { status ->
            assertTrue("$status 必须进兜底清理参数（否则收敛失败的行永远清不掉）", status in args)
        }
        // 两条时间判据：终态回退 ended_at→started_at；非终态只看 started_at
        assertTrue(where.contains("CASE WHEN ended_at > 0 THEN ended_at ELSE started_at END"))
        assertEquals(2, args.count { it == "500" })
    }

    @Test
    fun `清理子句状态集合由常量推导而不是手写`() {
        // 反证：把参数里的状态全部换掉后再取一次子句，状态值必须完全来自 TaskRecordStatus ——
        // 手写常量很容易在新增状态时漏改（这正是「历史永久多一条」的成因）。
        val (_, args) = TaskRecordDao.purgeWhereFinished(0L)
        val statusArgs = args.filter { !it.all { ch -> ch.isDigit() } }
        assertEquals(
            (TaskRecordStatus.FINISHED + TaskRecordStatus.UNFINISHED).toSet(),
            statusArgs.toSet(),
        )
    }

    @Test
    fun `时间比较必须显式 CAST 否则 whereArgs 按文本绑定会退化成恒真`() {
        // 2026-12-22 复核发现的真机级缺陷：delete(table, where, Array<String>) 把参数按 TEXT 绑定，
        // 而 CASE 表达式没有亲和性 → `INTEGER < TEXT` 恒为真 → 「按结束时间过期」变成「全删终态」。
        // 这条只钉「CAST 还在」：真正的行为验证在 .panelfm-tools/runs/fix-data-2/check_purge_sql.py
        // （真实 SQLite 执行从本函数抽出的 WHERE，并证明去掉 CAST 会多删 new-done/new-cancelled/new-interrupted）。
        val (where, _) = TaskRecordDao.purgeWhereFinished(0L)
        assertTrue("终态支必须 CAST 时间表达式", where.contains("CAST(CASE WHEN ended_at > 0 THEN ended_at ELSE started_at END AS INTEGER)"))
        assertTrue("非终态支同样 CAST 列", where.contains("CAST(started_at AS INTEGER)"))
        assertEquals("两个时间参数都要 CAST 成 INTEGER", 2, Regex("CAST\\(\\? AS INTEGER\\)").findAll(where).count())
    }

    private fun sampleRecord(status: String) = TaskRecord(
        id = 1,
        taskId = "t1",
        op = com.u707t.panelfm.core.model.TransferOp.COPY,
        title = "复制 1 项",
        status = status,
        bytes = 10,
        fileCount = 1,
        startedAt = 100,
        endedAt = 0,
        error = null,
        sources = listOf(com.u707t.panelfm.core.vfs.VfsUri.parse("local://emulated/a.txt")),
        destDir = com.u707t.panelfm.core.vfs.VfsUri.parse("local://emulated/dest"),
        verify = com.u707t.panelfm.core.model.VerifyMode.NONE,
        conflict = com.u707t.panelfm.core.model.ConflictPolicy.ASK,
        okCount = 0,
        skippedCount = 0,
        failedCount = 0,
    )
}
