package com.u707t.panelfm.ui.tasks

import com.u707t.panelfm.core.data.TaskRecord
import com.u707t.panelfm.core.data.TaskRecordStatus
import com.u707t.panelfm.core.model.ConflictPolicy
import com.u707t.panelfm.core.model.TransferOp
import com.u707t.panelfm.core.model.VerifyMode
import com.u707t.panelfm.core.transfer.FailedItem
import com.u707t.panelfm.core.vfs.VfsUri
import org.junit.Assert.assertEquals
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
}
