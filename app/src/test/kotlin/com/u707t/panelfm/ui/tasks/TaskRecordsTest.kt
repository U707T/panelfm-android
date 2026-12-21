package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.transfer.FailedItem
import com.u707t.panelfm.core.transfer.needsConflictPrompt
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务历史两条 UI 纯逻辑（v2.8.0 Wave B · A2 / B1）。
 *
 * 本机没有 Android SDK，Compose 里那段跑不了；这两个函数是「重跑一次任务」和
 * 「复制失败原因」的全部决策逻辑，钉在这里可以在 CI 的 `testDebugUnitTest` 里验证。
 */
class TaskRecordsTest {

    private fun uri(path: String) = VfsUri.parse("local://emulated$path")

    private fun record(
        dest: VfsUri? = uri("/backup"),
        sources: List<VfsUri> = listOf(uri("/a.txt"), uri("/b.txt")),
        op: TransferOp = TransferOp.COPY,
        status: String = TaskRecordStatus.DONE,
        failedCount: Int = 0,
    ) = TaskRecord(
        id = 1,
        taskId = "t1",
        op = op,
        title = "复制 2 项",
        status = status,
        bytes = 2048,
        fileCount = sources.size,
        startedAt = 100,
        endedAt = 200,
        error = null,
        sources = sources,
        destDir = dest,
        verify = VerifyMode.HASH,
        conflict = ConflictPolicy.OVERWRITE,
        okCount = 2,
        skippedCount = 0,
        failedCount = failedCount,
    )

    @Test
    fun `重建请求保留源 目标 操作 冲突策略 与校验档位`() {
        val request = rerunRequestOf(record(op = TransferOp.MOVE, failedCount = 1))
        assertTrue(request != null)
        assertEquals(listOf(uri("/a.txt"), uri("/b.txt")), request?.sources)
        assertEquals(uri("/backup"), request?.destDir)
        assertEquals(TransferOp.MOVE, request?.op)
        assertEquals(ConflictPolicy.OVERWRITE, request?.conflict)
        assertEquals(VerifyMode.HASH, request?.verify)
        assertTrue(request!!.destinations.isEmpty())
    }

    @Test
    fun `失败重试任务在历史重跑时保留层级和保留两者名称`() {
        val destinations = mapOf(
            uri("/a.txt") to uri("/backup/folder (1)/a (1).txt"),
            uri("/b.txt") to uri("/backup/subfolder/b.txt"),
        )
        for (status in listOf(TaskRecordStatus.RUNNING, TaskRecordStatus.FAILED, TaskRecordStatus.DONE)) {
            val request = rerunRequestOf(record(status = status).copy(destinations = destinations))
            assertEquals(destinations, request?.destinations)
            assertEquals(uri("/backup"), request?.destDir)
        }
    }

    @Test
    fun `缺目标目录或源为空时不提供重跑`() {
        assertNull(rerunRequestOf(record(dest = null)))
        assertNull(rerunRequestOf(record(sources = emptyList())))
    }

    @Test
    fun `已完整成功的移动不可重跑 但失败的移动仍可`() {
        // 源已经被搬走：原样重跑只会得到一排「源不存在」失败。
        assertNull(rerunRequestOf(record(op = TransferOp.MOVE, failedCount = 0)))
        // 有失败项：可能有没搬成功的源，允许重跑。
        assertTrue(rerunRequestOf(record(op = TransferOp.MOVE, failedCount = 1)) != null)
    }

    @Test
    fun `失败原因文本包含每个源与原因`() {
        val text = failureReportText(
            title = "复制 2 项",
            failures = listOf(
                FailedItem(uri("/a.txt"), "权限不足"),
                FailedItem(uri("/b.txt"), "已复制但删除源失败：占用", sourceCopied = true),
            ),
            failureTotal = 3,
        )
        assertTrue(text.contains("复制 2 项"))
        assertTrue(text.contains("失败 3 项"))
        assertTrue(text.contains("/a.txt"))
        assertTrue(text.contains("权限不足"))
        assertTrue(text.contains("仅删源失败"))
        assertTrue(text.contains("上限"))
    }

    @Test
    fun `整个任务失败时文本包含原因`() {
        val text = failureReportText("复制 1 项", "目标空间不足")
        assertTrue(text.contains("失败原因：目标空间不足"))
    }

    // ---------------------------------------------------------------- 跨进程续跑的冲突策略（2026-12-22 审计 🔵）

    @Test
    fun `跨进程续跑重跑时默认跳过已存在的目标`() {
        // 进程被杀后遗留的记录：上一轮已经复制完的目标全都存在，而进程内状态已消失、
        // .part 只覆盖「当前那个文件」→ 默认 ASK 会为每个已完成文件弹一次冲突框。
        for (status in listOf(
            TaskRecordStatus.RUNNING,
            TaskRecordStatus.PAUSED,
            TaskRecordStatus.QUEUED,
            TaskRecordStatus.INTERRUPTED, // 被冷启动收敛出来的「上次没跑完」
        )) {
            val request = rerunRequestOf(record(status = status).copy(conflict = ConflictPolicy.ASK))
            assertEquals("$status 重跑必须默认跳过已存在的目标", ConflictPolicy.SKIP, request?.conflict)
            assertTrue(
                "$status 重跑不能产生冲突询问（引擎只在 ASK 时问）",
                request != null && !request.conflict.needsConflictPrompt(),
            )
        }
    }

    @Test
    fun `终态记录的普通重试仍按原策略询问`() {
        val failed = rerunRequestOf(record(status = TaskRecordStatus.FAILED).copy(conflict = ConflictPolicy.ASK))
        assertEquals("失败记录重试不是续跑，保持逐项询问", ConflictPolicy.ASK, failed?.conflict)
        assertTrue(failed != null && failed.conflict.needsConflictPrompt())
        val done = rerunRequestOf(record(status = TaskRecordStatus.DONE).copy(conflict = ConflictPolicy.ASK))
        assertEquals(ConflictPolicy.ASK, done?.conflict)
    }

    @Test
    fun `用户显式选过的覆盖与保留两者不被降级`() {
        // 「显式覆盖入口保持不变」：只降级默认 ASK，不替用户改决定。
        val overwrite = rerunRequestOf(
            record(status = TaskRecordStatus.RUNNING).copy(conflict = ConflictPolicy.OVERWRITE),
        )
        assertEquals(ConflictPolicy.OVERWRITE, overwrite?.conflict)
        val keepBoth = rerunRequestOf(
            record(status = TaskRecordStatus.INTERRUPTED).copy(conflict = ConflictPolicy.KEEP_BOTH),
        )
        assertEquals(ConflictPolicy.KEEP_BOTH, keepBoth?.conflict)
    }

    @Test
    fun `历史行写明续跑会跳过已存在的目标`() {
        assertTrue(
            "续跑行要写明跳过，否则用户以为会把已存在的目标再覆盖一遍",
            historySubtitle(record(status = TaskRecordStatus.RUNNING).copy(conflict = ConflictPolicy.ASK))
                .contains("已存在的目标将跳过"),
        )
        assertTrue(
            historySubtitle(record(status = TaskRecordStatus.INTERRUPTED).copy(conflict = ConflictPolicy.ASK))
                .contains("已存在的目标将跳过"),
        )
        assertFalse(
            "已完成的行不该出现这句",
            historySubtitle(record(status = TaskRecordStatus.DONE).copy(conflict = ConflictPolicy.ASK))
                .contains("已存在的目标"),
        )
    }

    // ---------------------------------------------------------------- 脚注必须按策略分叉（2026-12-22 复核 R3）

    @Test
    fun `ASK 续跑脚注写跳过并说明不弹框`() {
        val interrupted = record(status = TaskRecordStatus.INTERRUPTED).copy(conflict = ConflictPolicy.ASK)
        val note = resumeConflictNote(interrupted)
        assertEquals("重跑时已存在的目标将跳过（不弹冲突框）", note)
        // 与 rerunRequestOf 的实际行为一致：ASK 被降级成 SKIP
        assertEquals(ConflictPolicy.SKIP, rerunRequestOf(interrupted)?.conflict)
    }

    @Test
    fun `OVERWRITE 续跑脚注写覆盖 不能说成跳过`() {
        val interrupted = record(status = TaskRecordStatus.INTERRUPTED).copy(conflict = ConflictPolicy.OVERWRITE)
        val note = resumeConflictNote(interrupted)
        assertEquals("重跑时已存在的目标将被覆盖", note)
        assertFalse("旧文案在这里反向说谎（实际会覆盖）：$note", note!!.contains("跳过"))
        // 与 rerunRequestOf 的实际行为一致：显式覆盖不被降级
        assertEquals(ConflictPolicy.OVERWRITE, rerunRequestOf(interrupted)?.conflict)
        // 历史行里也必须是「覆盖」
        assertTrue(historySubtitle(interrupted).contains("将被覆盖"))
    }

    @Test
    fun `KEEP_BOTH 续跑脚注写保留两份 且非续跑记录没有脚注`() {
        val keepBoth = record(status = TaskRecordStatus.RUNNING).copy(conflict = ConflictPolicy.KEEP_BOTH)
        assertEquals("重跑时已存在的目标会保留两份", resumeConflictNote(keepBoth))
        assertEquals(ConflictPolicy.KEEP_BOTH, rerunRequestOf(keepBoth)?.conflict)
        // 非续跑（终态）记录：不写「已存在目标怎么处理」—— 那是重试，不是续跑
        assertNull(resumeConflictNote(record(status = TaskRecordStatus.FAILED).copy(conflict = ConflictPolicy.ASK)))
        assertFalse(
            historySubtitle(record(status = TaskRecordStatus.FAILED).copy(conflict = ConflictPolicy.ASK))
                .contains("已存在的目标"),
        )
    }

    // ------------------------------------------------------------------ 历史行文案（2026-12-22 审计）
    @Test
    fun `冷启动收敛的 INTERRUPTED 有独立文案 不与已取消混淆`() {
        val interrupted = historySubtitle(record(status = TaskRecordStatus.INTERRUPTED))
        assertTrue("应说明是进程被结束", interrupted.contains("上次中断"))
        assertTrue("不能让用户以为是主动取消", !interrupted.contains("已取消"))
        assertTrue("应说明断点还在，避免用户以为要全量重传", interrupted.contains("断点已保留"))
        // 已取消仍是它自己的文案
        assertTrue(historySubtitle(record(status = TaskRecordStatus.CANCELLED)).contains("已取消"))
    }

    @Test
    fun `每个状态都有可读文案 且未收敛的非终态仍标出上次中断`() {
        val statuses = (TaskRecordStatus.UNFINISHED + TaskRecordStatus.FINISHED).toList()
        statuses.forEach { status ->
            val text = historySubtitle(record(status = status))
            assertTrue("$status 不能原样吐英文常量", !text.startsWith(status))
        }
        assertTrue(historySubtitle(record(status = TaskRecordStatus.RUNNING)).contains("上次中断"))
        assertTrue(historySubtitle(record(status = TaskRecordStatus.DONE)).contains("已完成"))
    }

    @Test
    fun `历史文案包含计数 目标 与校验结果`() {
        val text = historySubtitle(record(status = TaskRecordStatus.INTERRUPTED).copy(okCount = 3, failedCount = 1))
        assertTrue(text.contains("成功 3"))
        assertTrue(text.contains("失败 1"))
        assertTrue(text.contains("/backup"))
        assertTrue(text.contains("校验："))
    }
}
